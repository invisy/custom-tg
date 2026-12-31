#!/usr/bin/env python3
"""Turns a clean checkout of Telegram for Android into TG Voice.

prepare.py <telegram dir> <whisper.cpp dir> <dir of tinyasr's models>
Takes APP_ID, APP_NAME (versions.env) and TELEGRAM_API_ID, TELEGRAM_API_HASH and,
if there is one, GOOGLE_SERVICES_JSON (repository secrets) from the environment.
"""
import gzip
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path
from xml.sax.saxutils import escape

ROOT = Path(__file__).resolve().parent.parent
OFFICIAL_ID = "org.telegram.messenger"
SPEECH = ("en-ru-uk.tzf", "silero_vad.onnx", "tinylid.bin", "tinypar.tpar")  # SpeechBundle.java unpacks them


def fail(message):
    print(f"::error::{message}")
    sys.exit(1)


def edit(path, replace, at_least=1):
    text = path.read_text(encoding="utf-8")
    new, n = replace(text)
    if n < at_least:
        fail(f"{path}: nothing to change, Telegram's code is different now")
    path.write_text(new, encoding="utf-8")


def swap(old, new):
    return lambda text: (text.replace(old, new), text.count(old))


def firebase(text, app_id):
    """The user's google-services.json (secret GOOGLE_SERVICES_JSON): push notifications. Its values are never printed."""
    try:
        config = json.loads(text)
    except ValueError:
        fail("Secret GOOGLE_SERVICES_JSON is not JSON: copy the whole file, from the first { to the last }")
    if "private_key" in config:
        fail("Secret GOOGLE_SERVICES_JSON holds the service account key. That file is only for my.telegram.org; "
             "here goes google-services.json. Replace the secret")
    packages = [c.get("client_info", {}).get("android_client_info", {}).get("package_name") for c in config.get("client", [])]
    if app_id not in packages:
        fail(f"google-services.json has no Android app {app_id}: add one with this package name in Firebase")
    return json.dumps(config, indent=2)


def main():
    telegram, whisper, models = (Path(p).resolve() for p in sys.argv[1:4])
    app_id, app_name = os.environ["APP_ID"], os.environ["APP_NAME"]
    api_id = os.environ.get("TELEGRAM_API_ID", "").strip()
    api_hash = os.environ.get("TELEGRAM_API_HASH", "").strip().lower()
    if not re.fullmatch(r"\d{2,12}", api_id):
        fail("Secret TELEGRAM_API_ID is missing or is not a number (Settings > Secrets and variables > Actions)")
    if not re.fullmatch(r"[0-9a-f]{32}", api_hash):
        fail("Secret TELEGRAM_API_HASH is missing or is not 32 hexadecimal characters")

    subprocess.run(["git", "apply", "--whitespace=nowarn", str(ROOT / "patches/telegram.patch")], cwd=telegram, check=True)
    shutil.copytree(ROOT / "overlay", telegram, dirs_exist_ok=True)

    module = telegram / "TMessagesProj_Modules/parakeet/src/main"
    shutil.copytree(whisper, module / "cpp/whisper.cpp", ignore=shutil.ignore_patterns(".git", "for-tests-*"), dirs_exist_ok=True)

    # not ".gz": the build tools would unpack it
    assets = telegram / "TMessagesProj/src/main/assets/speech"
    assets.mkdir(parents=True, exist_ok=True)
    for name in SPEECH:
        packed = models / f"{name}.gz"
        with gzip.open(packed) as f:
            if len(f.read(1 << 16)) < 1 << 16:
                fail(f"{packed} is not a model")
        shutil.copyfile(packed, assets / f"{name}.packed")

    main_src = telegram / "TMessagesProj/src/main"
    java = main_src / "java/org/telegram"
    edit(java / "messenger/BuildVars.java",
         lambda t: re.subn(r"int APP_ID = \d+;", f"int APP_ID = {api_id};", t))
    edit(java / "messenger/BuildVars.java",
         lambda t: re.subn(r'String APP_HASH = "[0-9a-f]+";', f'String APP_HASH = "{api_hash}";', t))

    # A package and an account type of its own: installs beside the official app
    quoted = swap(f'"{OFFICIAL_ID}"', f'"{app_id}"')
    edit(telegram / "gradle.properties", swap(f"APP_PACKAGE={OFFICIAL_ID}\n", f"APP_PACKAGE={app_id}\n"))
    services = os.environ.get("GOOGLE_SERVICES_JSON", "").strip()
    if services:
        (telegram / "TMessagesProj_App/google-services.json").write_text(firebase(services, app_id), encoding="utf-8")
        print("Push notifications: the user's Firebase project")
    else:
        edit(telegram / "TMessagesProj_App/google-services.json", quoted)
        print("Push notifications: no Firebase project (secret GOOGLE_SERVICES_JSON)")
    edit(java / "messenger/ContactsController.java", quoted)
    for name in ("auth.xml", "auth_menu.xml", "sync_contacts.xml"):
        edit(main_src / "res/xml" / name, quoted)

    # Telegram asks unofficial apps not to carry its name
    for strings in sorted((main_src / "res").glob("values*/strings.xml")):
        edit(strings, lambda t: re.subn(r'(<string name="AppName">)[^<]*(</string>)',
                                        lambda m: m[1] + escape(app_name) + m[2], t), at_least=0)
    print("Prepared", app_id)


if __name__ == "__main__":
    main()
