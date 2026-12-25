#!/usr/bin/env python3
"""Собрать Дьяк, создать коммит и опубликовать сборки как GitHub Release."""

from __future__ import annotations

import argparse
import re
import shutil
import subprocess
import sys
from pathlib import Path
from urllib.parse import urlsplit


PROJECT = Path(__file__).resolve().parent
VERSION_MATCH = re.search(r'(?m)^version = "([^"]+)"', (PROJECT / "common/Cargo.toml").read_text(encoding="utf-8"))
if VERSION_MATCH is None:
    raise RuntimeError("Не удалось определить версию Дьяка из common/Cargo.toml")
PROGRAM_VERSION = VERSION_MATCH.group(1)
RELEASE_TAG = f"v{PROGRAM_VERSION}"
GITHUB_REPOSITORY = "ShchukarevAN/dyak"
GITHUB_REMOTE_URL = "https://github.com/ShchukarevAN/dyak.git"
EXPECTED_REMOTE = "github.com/shchukarevan/dyak"
BRANCH = "main"
DEFAULT_AUTHOR_NAME = "ShchukarevAN"
DEFAULT_AUTHOR_EMAIL = "ShchukarevAN@users.noreply.github.com"
DEFAULT_COMMIT_MESSAGE = "Обновление Дьяка и сборок"
MAX_RELEASE_ASSET_SIZE = 2 * 1024 * 1024 * 1024

BUILD_COMMANDS = (
    ("Linux", ["bash", "linux/build-dyak.sh"]),
    ("Windows", ["bash", "windows/build.sh"]),
    ("Android", ["bash", "android/build.sh"]),
)
BUILD_ARTIFACTS = (
    Path("linux/dyak"),
    Path(f"linux/Dyak-{PROGRAM_VERSION}-linux-x86_64.AppImage"),
    Path(f"windows/Dyak-{PROGRAM_VERSION}-windows-x86_64.exe"),
    Path(f"android/Dyak-{PROGRAM_VERSION}-android.apk"),
)
SENSITIVE_NAMES = {
    ".env",
    ".env.local",
    ".env.production",
    "credentials.json",
    "token.json",
    "id_rsa",
    "id_ed25519",
    "ключ к гитхаб.txt",
}
SECRET_PATTERNS = (
    re.compile(rb"gh[pousr]_[A-Za-z0-9_]{20,}"),
    re.compile(rb"github_pat_[A-Za-z0-9_]{20,}"),
    re.compile(rb"AKIA[0-9A-Z]{16}"),
    re.compile(rb"-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----"),
)
# Build scripts remap their own home paths to the dedicated "dyak" account.
# Avoid embedding a workstation username in Git-tracked content.
LINUX_HOME = re.compile(rb"/" + b"home/" + rb"([^/\s\"<>]+)")
WINDOWS_USER = re.compile(rb"(?i)[A-Z]:\\Users\\([^\\/\s\"<>]+)")
GITHUB_NOREPLY = re.compile(r"^[^@\s]+@users\.noreply\.github\.com$", re.IGNORECASE)
SAFE_PATH_USERS = {"user", "username", "redacted", "test", "tester", "runner", "dyak"}


class PublishError(RuntimeError):
    pass


def git(args: list[str], *, check: bool = True, text: bool = True) -> subprocess.CompletedProcess:
    result = subprocess.run(
        ["git", *args],
        cwd=PROJECT,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=text,
        encoding="utf-8" if text else None,
        errors="replace" if text else None,
    )
    if check and result.returncode:
        detail = result.stderr.strip() if text else "Git command failed."
        raise PublishError(detail or f"git {' '.join(args)} завершился с ошибкой {result.returncode}.")
    return result


def ensure_repository() -> str:
    if not PROJECT.is_dir():
        raise PublishError(f"Не найден каталог проекта: {PROJECT}")
    root_result = git(["rev-parse", "--show-toplevel"], check=False)
    if root_result.returncode:
        raise PublishError(
            "В корне Дьяка нет Git-репозитория. Для безопасной инициализации запустите скрипт с --apply."
        )
    top = Path(root_result.stdout.strip()).resolve()
    if top != PROJECT.resolve():
        raise PublishError(f"Ожидался корень репозитория {PROJECT}, найден {top}.")

    branch = git(["branch", "--show-current"]).stdout.strip()
    if branch != BRANCH:
        raise PublishError(f"Публикация разрешена только из {BRANCH} (сейчас: {branch or 'detached HEAD'}).")

    remote = git(["remote", "get-url", "origin"]).stdout.strip()
    if remote.startswith("git@"):
        host, path = remote[4:].split(":", 1)
    else:
        parsed = urlsplit(remote if "://" in remote else "ssh://" + remote)
        host, path = parsed.hostname or "", parsed.path.lstrip("/")
    identity = f"{host.lower()}/{path.removesuffix('.git').strip('/').lower()}"
    if identity != EXPECTED_REMOTE:
        raise PublishError("origin должен указывать на github.com/ShchukarevAN/dyak.")
    return branch


def bootstrap_repository() -> None:
    git_dir = PROJECT / ".git"
    if git_dir.exists() and (not git_dir.is_dir() or any(git_dir.iterdir())):
        raise PublishError(
            "Каталог .git уже существует и не пуст, но Git не распознаёт его. "
            "Оставил его без изменений; проверьте Git-метаданные вручную."
        )

    print("Создаю корневой Git-репозиторий Дьяка и подключаю origin.")
    git(["init", "--initial-branch", BRANCH])
    git(["remote", "add", "origin", GITHUB_REMOTE_URL])
    fetched = git(
        ["fetch", "origin", f"+refs/heads/{BRANCH}:refs/remotes/origin/{BRANCH}"],
        check=False,
    )
    if fetched.returncode:
        detail = fetched.stderr.strip() or "git fetch завершился с ошибкой."
        raise PublishError(f"Не удалось получить origin/{BRANCH}: {detail}")

    # --mixed обновляет HEAD и индекс по GitHub, оставляя текущие файлы на месте.
    git(["reset", "--mixed", f"origin/{BRANCH}"])
    git(["branch", f"--set-upstream-to=origin/{BRANCH}", BRANCH])
    print("Файлы проекта оставлены на месте; origin/main подключён.")


def status_text() -> str:
    return git(["status", "--short", "--untracked-files=all", "--", "."]).stdout.strip()


def staged_paths() -> list[str]:
    raw = git(["diff", "--cached", "--name-only", "-z"], text=False).stdout
    return [part.decode("utf-8", "replace") for part in raw.split(bytes([0])) if part]


def changed_paths() -> list[str]:
    raw = git(["status", "--porcelain=v1", "-z", "--untracked-files=all"], text=False).stdout
    entries = [entry for entry in raw.split(bytes([0])) if entry]
    paths: list[str] = []
    index = 0
    while index < len(entries):
        entry = entries[index]
        index += 1
        if len(entry) < 4:
            continue
        status = entry[:2]
        paths.append(entry[3:].decode("utf-8", "replace"))
        if b"R" in status or b"C" in status:
            if index < len(entries):
                paths.append(entries[index].decode("utf-8", "replace"))
                index += 1
    return list(dict.fromkeys(paths))


def is_build_artifact(path: str) -> bool:
    return path in {item.as_posix() for item in BUILD_ARTIFACTS}


def is_protected(path: str) -> bool:
    name = Path(path).name.lower()
    if name in SENSITIVE_NAMES or name.endswith((".pem", ".p12", ".pfx", ".key", ".swp", ".swo", ".kate-swp")):
        return True
    return name.startswith(".env.") or name.endswith("~")


def confirm(prompt: str) -> bool:
    answer = input(f"{prompt} [y/N]: ").strip().lower()
    return answer in {"y", "yes", "д", "да"}


def ensure_author() -> None:
    saved_name = git(["config", "--local", "--get", "user.name"], check=False).stdout.strip()
    saved_email = git(["config", "--local", "--get", "user.email"], check=False).stdout.strip()
    name_default = saved_name or DEFAULT_AUTHOR_NAME
    email_default = saved_email if GITHUB_NOREPLY.fullmatch(saved_email) else DEFAULT_AUTHOR_EMAIL
    name = input(f"Публичное имя автора коммита [{name_default}]: ").strip() or name_default
    email = input(f"GitHub noreply email [{email_default}]: ").strip() or email_default
    if not name or not GITHUB_NOREPLY.fullmatch(email):
        raise PublishError("Укажите GitHub noreply email вида ID+login@users.noreply.github.com.")
    if saved_name != name:
        git(["config", "--local", "user.name", name])
    if saved_email != email:
        git(["config", "--local", "user.email", email])


def scan_staged(paths: list[str]) -> list[tuple[str, str]]:
    findings: list[tuple[str, str]] = []
    for path in paths:
        if is_protected(path):
            findings.append((path, "имя похоже на файл с секретом или локальными данными"))
            continue
        blob = git(["show", f":{path}"], check=False, text=False)
        if blob.returncode:
            continue  # Удалённый staged-файл не содержит новых данных для публикации.
        data: bytes = blob.stdout
        if any(pattern.search(data) for pattern in SECRET_PATTERNS):
            findings.append((path, "обнаружен формат токена или приватного ключа"))
            continue
        local_path_found = False
        for line in data.splitlines():
            normalized = line.replace(b"\\\\", b"\\")
            components = [match.decode("utf-8", "replace").lower() for match in LINUX_HOME.findall(normalized)]
            components += [match.decode("utf-8", "replace").lower() for match in WINDOWS_USER.findall(normalized)]
            if any(component not in SAFE_PATH_USERS for component in components):
                local_path_found = True
                break
        if local_path_found:
            findings.append((path, "путь содержит имя локального пользователя"))
    return findings


def ensure_gh() -> None:
    if shutil.which("gh") is None:
        raise PublishError("Для загрузки сборок нужен GitHub CLI (gh). Установите его и выполните gh auth login.")
    auth = subprocess.run(
        ["gh", "auth", "status", "--hostname", "github.com"],
        cwd=PROJECT,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if auth.returncode:
        raise PublishError("GitHub CLI не авторизован для github.com. Выполните gh auth login.")


def default_tag() -> str:
    return RELEASE_TAG


def ensure_tag_available(tag: str) -> bool:
    git(["check-ref-format", f"refs/tags/{tag}"])
    result = git(["ls-remote", "--tags", "--refs", "origin", f"refs/tags/{tag}"], check=False)
    if result.returncode:
        raise PublishError("Не удалось проверить существование тега на GitHub; публикацию остановил.")
    if result.stdout.strip():
        release = subprocess.run(
            ["gh", "release", "view", tag, "--repo", GITHUB_REPOSITORY],
            cwd=PROJECT,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if release.returncode:
            raise PublishError(f"Тег {tag} уже существует, но GitHub Release не найден; выберите другой --tag.")
        print(f"Release {tag} уже существует; после сборки обновлю его assets.")
        return True
    return False


def build_all() -> list[Path]:
    for platform, command in BUILD_COMMANDS:
        print(f"\n=== Сборка {platform} ===", flush=True)
        result = subprocess.run(command, cwd=PROJECT)
        if result.returncode:
            raise PublishError(f"Сборка {platform} завершилась с кодом {result.returncode}; коммит и публикация отменены.")

    for artifact in BUILD_ARTIFACTS:
        path = PROJECT / artifact
        if not path.is_file() or path.stat().st_size == 0:
            raise PublishError(f"Сборка не создала ожидаемый файл: {artifact}")
        if path.stat().st_size >= MAX_RELEASE_ASSET_SIZE:
            raise PublishError(f"{artifact} превышает лимит размера одного GitHub Release asset (2 GiB).")
        print(f"Артефакт: {artifact} ({path.stat().st_size / (1024 * 1024):.1f} MiB)")
    return list(BUILD_ARTIFACTS)


def push_pending() -> bool:
    fetched = git(["fetch", "origin"], check=False)
    if fetched.returncode:
        print("Не удалось проверить origin; локальный коммит сохранён, push и Release не выполнены.")
        if fetched.stderr.strip():
            print(fetched.stderr.strip())
        return False

    remote_ref = f"refs/remotes/origin/{BRANCH}"
    exists = git(["show-ref", "--verify", "--quiet", remote_ref], check=False).returncode == 0
    if exists:
        counts = git(["rev-list", "--left-right", "--count", f"origin/{BRANCH}...HEAD"]).stdout.split()
        remote_only, local_only = map(int, counts)
        if remote_only:
            print(f"origin/{BRANCH} содержит более новые коммиты. Остановился без force push.")
            return False
        if not local_only:
            print(f"origin/{BRANCH} уже совпадает с локальной веткой.")
            return True

    pushed = git(["push", "--set-upstream", "origin", BRANCH], check=False)
    if pushed.stdout.strip():
        print(pushed.stdout.strip())
    if pushed.stderr.strip():
        print(pushed.stderr.strip())
    if pushed.returncode:
        print("Push не выполнен; локальный коммит остался в main.")
        return False
    print("Коммит отправлен в origin/main.")
    return True


def create_release(tag: str, artifacts: list[Path], release_exists: bool) -> bool:
    commit = git(["rev-parse", "HEAD"]).stdout.strip()
    if not release_exists:
        create_command = [
            "gh",
            "release",
            "create",
            tag,
            "--repo",
            GITHUB_REPOSITORY,
            "--target",
            commit,
            "--title",
            f"Дьяк {PROGRAM_VERSION}",
            "--generate-notes",
        ]
        created = subprocess.run(create_command, cwd=PROJECT, text=True, encoding="utf-8", errors="replace")
        if created.returncode:
            print("Коммит уже отправлен, но GitHub Release создать не удалось.")
            return False

    upload_command = [
        "gh",
        "release",
        "upload",
        tag,
        *(str(path) for path in artifacts),
        "--repo",
        GITHUB_REPOSITORY,
        "--clobber",
    ]
    uploaded = subprocess.run(upload_command, cwd=PROJECT, text=True, encoding="utf-8", errors="replace")
    if uploaded.returncode:
        print("Release создан, но загрузка бинарников не завершилась. Commit уже отправлен.")
        return False

    verified = subprocess.run(
        [
            "gh", "release", "view", tag,
            "--repo", GITHUB_REPOSITORY,
            "--json", "assets",
            "--jq", ".assets[].name",
        ],
        cwd=PROJECT,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    expected_names = {path.name for path in artifacts}
    uploaded_names = set(verified.stdout.splitlines()) if verified.returncode == 0 else set()
    missing = expected_names - uploaded_names
    if verified.returncode or missing:
        detail = ", ".join(sorted(missing)) if missing else verified.stderr.strip()
        print(f"Release создан, но проверка assets не подтвердила все сборки: {detail}")
        return False

    print(f"Все {len(expected_names)} сборки загружены: https://github.com/{GITHUB_REPOSITORY}/releases/tag/{tag}")
    return True


def publish(message: str | None, tag: str | None) -> int:
    root_result = git(["rev-parse", "--show-toplevel"], check=False)
    if root_result.returncode:
        if not sys.stdin.isatty():
            raise PublishError("Для первичного подключения папки нужен интерактивный запуск --apply.")
        print(f"Папка {PROJECT} не подключена к GitHub.")
        print("Создам локальные Git-метаданные, подключу указанный origin/main и сохраню файлы на месте.")
        if not confirm("Подключить эту папку к github.com/ShchukarevAN/dyak?"):
            print("Отменено. Файлы проекта не изменены.")
            return 0
        bootstrap_repository()
    ensure_repository()
    already_staged = staged_paths()
    staged_protected = [path for path in already_staged if is_protected(path)]
    staged_artifacts = [path for path in already_staged if is_build_artifact(path)]
    if staged_protected:
        raise PublishError("Защищённые локальные файлы уже staged: " + ", ".join(staged_protected))
    if staged_artifacts:
        raise PublishError("Сборки staged для коммита. Сначала уберите их из staging: " + ", ".join(staged_artifacts))

    selected_tag = tag or default_tag()
    ensure_gh()
    release_exists = ensure_tag_available(selected_tag)

    print(f"Репозиторий: {PROJECT}")
    print(f"Ветка: {BRANCH}")
    print(f"GitHub Release: {selected_tag}")
    print("В коммит попадут исходники и скрипт публикации. Linux, Windows и Android сборки будут загружены в Release.")
    print("Изменения до сборки:")
    print(status_text() or "  нет незакоммиченных изменений")

    if not sys.stdin.isatty():
        raise PublishError("Режим --apply требует интерактивного подтверждения в терминале.")
    if not confirm("Собрать Linux, Windows и Android (4 файла), создать коммит, отправить его и загрузить артефакты в Release?"):
        print("Отменено. Сборка и публикация не запускались.")
        return 0

    artifacts = build_all()

    staged_deletions_raw = git(
        ["diff", "--cached", "--diff-filter=D", "--name-only", "-z"],
        text=False,
    ).stdout
    staged_deletions = {
        part.decode("utf-8", "replace")
        for part in staged_deletions_raw.split(bytes([0]))
        if part
    }
    paths_to_stage = [
        path for path in changed_paths()
        if not is_protected(path) and not is_build_artifact(path)
        # A staged deletion has no worktree or index entry left for `git add`
        # to match. It is already staged, so leave it in place.
        and (path not in staged_deletions or (PROJECT / path).exists() or (PROJECT / path).is_symlink())
    ]
    if paths_to_stage:
        literal_paths = [f":(literal){path}" for path in paths_to_stage]
        git(["add", "-A", "--", *literal_paths])

    paths = staged_paths()
    protected = [path for path in paths if is_protected(path)]
    staged_artifacts = [path for path in paths if is_build_artifact(path)]
    if protected:
        raise PublishError("Защищённые локальные файлы попали в staging: " + ", ".join(protected))
    if staged_artifacts:
        raise PublishError("Сборки попали в staging вместо Release: " + ", ".join(staged_artifacts))

    if paths:
        findings = scan_staged(paths)
        if findings:
            print("Публикация остановлена; проверьте файлы:")
            for path, reason in findings:
                print(f"  {path}: {reason}")
            return 2

        check = git(["diff", "--cached", "--check"], check=False)
        if check.returncode:
            print("git diff --cached --check нашёл замечания:")
            print(check.stdout.strip() or check.stderr.strip())
            if not confirm("Продолжить, оставив замечания без исправления?"):
                print("Коммит не создан; изменения остаются staged.")
                return 2

        summary = git(["diff", "--cached", "--shortstat"]).stdout.strip()
        print(f"Staged: {summary or str(len(paths)) + ' файлов'}")
        if not sys.stdin.isatty():
            raise PublishError("Создание коммита требует интерактивного подтверждения в терминале.")
        if not confirm(f"Создать коммит «{message or DEFAULT_COMMIT_MESSAGE}»?"):
            print("Коммит не создан; изменения остаются staged.")
            return 0

        ensure_author()
        if not message:
            message = input(f"Сообщение коммита [{DEFAULT_COMMIT_MESSAGE}]: ").strip() or DEFAULT_COMMIT_MESSAGE
        if not message:
            raise PublishError("Сообщение коммита не может быть пустым.")
        committed = git(["commit", "-m", message], check=False)
        if committed.stdout.strip():
            print(committed.stdout.strip())
        if committed.stderr.strip():
            print(committed.stderr.strip())
        if committed.returncode:
            return committed.returncode
    else:
        print("Исходники не изменились; опубликую сборки текущего HEAD.")

    if not push_pending():
        print("Release не создавался, поскольку коммит не подтверждён на origin/main.")
        return 1
    return 0 if create_release(selected_tag, artifacts, release_exists) else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply", action="store_true", help="собрать, создать commit + push и загрузить сборки в GitHub Release")
    parser.add_argument("--message", help="сообщение коммита")
    parser.add_argument("--tag", help=f"тег GitHub Release (по умолчанию {RELEASE_TAG})")
    args = parser.parse_args()
    try:
        if not args.apply:
            ensure_repository()
            print(f"Репозиторий: {PROJECT}")
            print(f"Ветка: {BRANCH}")
            print("Изменения для коммита:")
            print(status_text() or "  нет незакоммиченных изменений")
            print("Будут собраны и приложены к GitHub Release:")
            for artifact in BUILD_ARTIFACTS:
                print(f"  {artifact}")
            print("Только просмотр. Для сборки, commit + push и Release запустите с --apply.")
            return 0
        return publish(args.message, args.tag)
    except (OSError, PublishError) as error:
        print(f"Ошибка: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
