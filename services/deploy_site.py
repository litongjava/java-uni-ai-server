"""Install root-owned; run as dev. Only the reviewed build and Worker may deploy."""
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import urllib.request

ROOT = Path('/home/dev/code/project/study11')
REPO = ROOT / 'study11-ai-official-webite'
REMOTE = 'https://github.com/study11-ai/study11-ai-official-webite.git'
BIN = Path('/home/dev/.nvm/versions/node/v26.13.0/bin')
ENV = {'PATH': f'{BIN}:/usr/bin:/bin', 'HOME': '/home/dev', 'GIT_TERMINAL_PROMPT': '0', 'LANG': 'C.UTF-8'}
WORKER = 'study11-site'
SITE = 'https://study11.ai'
BUILD_HASH = '343609e7591e05b6ba91738c30b469507917b4c885d315069e676f217c03f3c1'
WORKER_HASH = 'fb7d62441eb5ecbd333c936c676d39c3c2f6cb63743c9fcee1a7a377d9cc954e'
CONFIG_HASH = 'e92a64bbe4b731f8727ca3aa3d2388813e9fc2bf03f75dfd5a62c2ba35acd0bc'


def run(*args, cwd=REPO, timeout=90):
    return subprocess.check_output(args, cwd=cwd, env=ENV, timeout=timeout,
                                   stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


class ValidationError(ValueError):
    """Only fixed error codes may be returned to the deployment client."""


def require(condition, code='validation_failed'):
    if not condition:
        raise ValidationError(code)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def build(work):
    # Fetch a snapshot, not a mutable checkout. Do not run repository hooks, filters or package installers.
    git = ['git', '-c', 'core.hooksPath=/dev/null']
    run(*git, 'fetch', '--no-tags', '--no-recurse-submodules', REMOTE, 'refs/heads/main')
    commit = run(*git, 'rev-parse', 'FETCH_HEAD').decode().strip()
    require(re.fullmatch('[a-f0-9]{40}', commit))
    require(run(*git, 'ls-remote', REMOTE, 'refs/heads/main').decode().split()[0] == commit)
    paths = ['build.mjs', 'data/library.json', 'data/lesson-order.json', 'src/home.html', 'public', 'worker/video.mjs']
    for item in run(*git, 'ls-tree', '-rz', commit, '--', *paths).split(b'\0'):
        if not item:
            continue
        meta, path = item.decode().split('\t', 1)
        mode, kind, oid = meta.split()
        require(mode in ('100644', '100755') and kind == 'blob')
        require(re.fullmatch('[a-zA-Z0-9_./-]+', path) and '..' not in path and not path.startswith('/'))
        dest = work / path
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(run(*git, 'cat-file', 'blob', oid))
    require(digest(work / 'build.mjs') == BUILD_HASH, 'build_script_hash_mismatch')
    require(digest(work / 'worker/video.mjs') == WORKER_HASH, 'worker_hash_mismatch')
    require((work / 'data/lesson-order.json').is_file(), 'lesson_order_missing')
    lessons = json.loads((work / 'data/library.json').read_bytes())
    require(lessons and all(l['subject'] in ('math', 'physics', 'chemistry', 'cs') and
                            re.fullmatch('[a-z0-9_]+', l['slug']) for l in lessons), 'invalid_lesson_metadata')
    # Nothing from HOME, no network and no service secrets inside Node.
    run('bwrap', '--unshare-all', '--die-with-parent', '--new-session', '--clearenv',
        '--ro-bind', '/usr', '/usr', '--symlink', 'usr/lib', '/lib', '--symlink', 'usr/lib64', '/lib64',
        '--dev', '/dev', '--proc', '/proc', '--tmpfs', '/tmp', '--ro-bind', BIN / 'node', '/node',
        '--bind', work, '/site', '--chdir', '/site', '/node', 'build.mjs', cwd=work)
    out = work / '.cloudflare/output/v1/workers/default'
    require(digest(out / 'bundle/video.mjs') == WORKER_HASH, 'worker_bundle_hash_mismatch')
    require(digest(out / 'worker.config.json') == CONFIG_HASH, 'worker_config_hash_mismatch')
    require((out / 'assets/index.html').is_file() and (out / 'assets/sitemap.xml').is_file())
    for lesson in lessons:
        slug = lesson['slug'].replace('_', '-')
        for lang in ('', 'zh'):
            require((out / 'assets' / lang / 'lessons' / lesson['subject'] / slug / 'index.html').is_file())
    return commit, len(lessons), out / 'assets'


def versions():
    data = json.loads(run('cf', 'workers', 'deployments', 'list', '--worker', WORKER, cwd=ROOT))
    return data['deployments'][0]['versions']


def verify(assets):
    for attempt in range(5):
        try:
            for name in ('index.html', 'sitemap.xml', 'lessons/math/index.html'):
                path = '/' + name.removesuffix('index.html')
                request = urllib.request.Request(SITE + path, headers={
                    'User-Agent': 'Study11-Deployment-Health/1.0 (+https://study11.ai)',
                })
                with urllib.request.urlopen(request, timeout=8) as response:
                    actual = response.read()
                    if name.endswith('.html'):
                        # Cloudflare Web Analytics adds its own script before </body>.
                        actual = re.sub(rb'<script [^>]*src="https://static\.cloudflareinsights\.com/beacon\.min\.js[^>]*></script>\n?',
                                        b'', actual)
                    require(response.status == 200 and actual == (assets / name).read_bytes())
            return True
        except (OSError, ValueError):
            time.sleep(3)
    return False


def main():
    stage = 'busy'
    try:
        with (ROOT / 'temp/study11-deploy.lock').open('a') as lock, tempfile.TemporaryDirectory(dir=ROOT / 'temp') as tmp:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            work = Path(tmp)
            stage = 'snapshot_failed'
            try:
                commit, count, assets = build(work)
            except ValidationError as error:
                stage = str(error)
                raise
            except json.JSONDecodeError:
                stage = 'invalid_library_json'
                raise
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
                stage = 'sandbox_build_failed' if error.cmd[0] == 'bwrap' else 'git_command_failed'
                raise
            stage = 'preflight_failed'
            deploy = ['cf', 'deploy', '--prebuilt', '--no-provision']
            run(*deploy, '--dry-run', cwd=work)
            if sys.argv[1:] == ['--check']:
                print(commit, count)
                return 0
            stage = 'version_lookup_failed'
            previous = versions()
            stage = 'deploy_failed'
            try:
                run(*deploy, cwd=work, timeout=240)
                stage = 'verification_failed'
                require(verify(assets))
            except Exception:
                failure = stage
                stage = 'rollback_unconfirmed'
                if versions() != previous:
                    run('cf', 'workers', 'deployments', 'create', '--worker', WORKER, '--strategy', 'percentage',
                        '--versions', json.dumps(previous), cwd=ROOT)
                    require(versions() == previous)
                stage = failure + '_previous_version_active'
                raise
            print(commit, count)
            return 0
    except Exception:
        print(stage)
        return 1


if __name__ == '__main__':
    sys.exit(main())
