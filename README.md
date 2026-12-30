# TG Whisper

Неофіційна збірка [Telegram для Android](https://github.com/DrKLO/Telegram), у якій голосові та відеоповідомлення розпізнає **Whisper small** ([whisper.cpp](https://github.com/ggml-org/whisper.cpp)) прямо на телефоні. Premium не потрібен. Застосунок не пов'язаний з командою Telegram.

## Як зібрати

1. На my.telegram.org → API development tools отримайте `api_id` та `api_hash`.
2. У репозиторії: **Settings → Secrets and variables → Actions** додайте секрети `TELEGRAM_API_ID` і `TELEGRAM_API_HASH`.
3. **Actions → Build APK → Run workflow**.
4. Коли збірка завершиться, відкрийте її та завантажте **TG-Whisper** у розділі Artifacts. У файлі буде `TG-Whisper.apk`.

## Як працює

- Кнопка **→A** біля голосового запускає Whisper. Модель (`ggml-small-q5_1`, близько 190 МБ) уже в APK.
- Перемикач: **Налаштування → Налаштування чатів → Transcription («Розшифровка») → Розпізнавати через Whisper**. Якщо вимкнути, працює вбудована модель Telegram.
- Текст лишається на телефоні й не зберігається в повідомленні для інших.
- Якщо закрити чат, розпізнавання зупиняється.

## Обмеження

- Лише 64-бітні ARM-телефони з інструкціями dotprod і fp16 (приблизно з 2018 року). На інших працює модель Telegram.
- Без власного Firebase push-сповіщення можуть не приходити. Дозвольте застосунку роботу у фоні.
- Карти та покупки через Google Play можуть не працювати.
- Автооновлення немає. Щоб оновити Telegram, змініть `TELEGRAM_COMMIT` у `versions.env`; іноді доведеться правити й `patches/telegram.patch`.
- APK підписано загальнодоступним тестовим ключем із репозиторію Telegram. Встановлюйте лише власні збірки. Для поширення замініть ключ.

## Структура

| Шлях | Що там |
|---|---|
| `patches/telegram.patch` | зміни в коді Telegram |
| `overlay/` | нові файли: модуль whisper, `WhisperAsr.java`, іконка |
| `scripts/prepare.py` | накладає все на чистий код Telegram |
| `test/run.sh` | перевірка рушія справжнім записом |
| `versions.env` | версії Telegram, whisper.cpp і моделі |

Ліцензія: GPL-2.0, як у Telegram.
