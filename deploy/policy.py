"""Проверки итогового Compose и отчёта Trivy перед выпуском."""

import json
import sys


def check_compose(config, image):
    if set(config["services"]) != {"bot"}:
        raise ValueError("Ожидался один сервис bot")
    bot = config["services"]["bot"]
    if bot.get("image") != image or "build" in bot or bot.get("pull_policy") != "never":
        raise ValueError("Compose должен использовать проверенный локальный образ")
    if (bot.get("user") != "10001:10001" or bot.get("privileged") or bot.get("cap_add")
            or "ALL" not in bot.get("cap_drop", []) or not bot.get("read_only")
            or "no-new-privileges:true" not in bot.get("security_opt", [])):
        raise ValueError("Для запуска требуется непривилегированный пользователь бота")


def check_scan(report, image):
    metadata = report["Metadata"]
    if image not in metadata["RepoTags"] or metadata["ImageConfig"]["config"]["User"] != "10001:10001":
        raise ValueError("В архиве другой образ или неверный пользователь")
    results = report["Results"]
    os_packages = [p for r in results if r.get("Class") == "os-pkgs" for p in r.get("Packages", [])]
    libraries = [p for r in results if r.get("Type") == "jar" for p in r.get("Packages", [])
                 if p.get("FilePath", "").lstrip("/").startswith("opt/assistant/app.jar/BOOT-INF/lib/")]
    if not os_packages or not any(p["Name"] == "org.springframework.boot:spring-boot" for p in libraries):
        raise ValueError("В отчёте Trivy нет пакетов ОС или зависимостей внутри app.jar")
    blocked = []
    for result in results:
        for issue in result.get("Vulnerabilities", []):
            severity = issue["Severity"]
            fixed = issue.get("FixedVersion", "").strip()
            if severity == "CRITICAL" or (severity == "HIGH" and fixed):
                blocked.append(f"{severity} {issue['VulnerabilityID']} {issue['PkgName']} "
                               f"{issue['InstalledVersion']} -> {fixed or 'нет исправления'}")
    if blocked:
        raise ValueError("\n".join(blocked))
    return len(os_packages), len(libraries)


if __name__ == "__main__":
    try:
        data = json.load(sys.stdin)
        if len(sys.argv) == 3 and sys.argv[1] == "trivy":
            packages, jars = check_scan(data, sys.argv[2])
            print(f"Trivy прошёл проверку. Пакетов ОС — {packages}, компонентов внутри JAR — {jars}.")
        elif len(sys.argv) == 3 and sys.argv[1] == "compose":
            check_compose(data, sys.argv[2])
        else:
            sys.exit("Usage: policy.py {compose|trivy} IMAGE")
    except (ValueError, KeyError, TypeError) as error:
        sys.exit(f"Выпуск заблокирован. {error}")
