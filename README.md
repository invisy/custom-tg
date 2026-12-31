# TG Voice

Неофіційна збірка [Telegram для Android](https://github.com/DrKLO/Telegram) з розпізнаванням мовлення на телефоні: текст голосових, субтитри для кружечків і відео. Premium не потрібен. Застосунок не пов'язаний з командою Telegram.

## Моделі

| | [tinyasr](https://github.com/dkaraush/tinyasr) (основна) | [Parakeet Ultra](https://huggingface.co/moondream/parakeet-ultra) (за бажанням) |
|---|---|---|
| Де береться | українська, російська й англійська вже в APK, інші мови завантажує Telegram | завантажується в налаштуваннях, 416 МБ |
| Коли обирати | щодня: швидка й легка | коли важлива точність |

Вибір: **Налаштування → Налаштування чатів → Transcription («Розшифровка»)**. Диктування завжди працює через tinyasr.

## Як користуватися

- **Голосові:** кнопка **→A**.
- **Кружечки:** **→A** створює субтитри поверх кружечка. Повернути текст під ним можна в налаштуваннях.
- **Відео:** кнопка **CC** у лівому нижньому куті відео в чаті або Live Captions у меню плеєра.
- Субтитри створюються один раз і зберігаються на телефоні; далі кнопка їх лише ховає або показує.
- Щоб розпізнати старі голосові наново іншою моделлю, видаліть локальні розшифровки в тих самих налаштуваннях.
- Текст лишається на телефоні й не зберігається в повідомленні для інших.

## Як зібрати

1. На my.telegram.org → API development tools отримайте `api_id` та `api_hash`.
2. У репозиторії: **Settings → Secrets and variables → Actions** додайте секрети `TELEGRAM_API_ID` і `TELEGRAM_API_HASH`.
3. **Actions → Build APK → Run workflow**.
4. Коли збірка завершиться, завантажте **TG-Voice** у розділі Artifacts (зберігається 3 дні).

## Push-сповіщення (за бажанням)

1. У [Firebase](https://console.firebase.google.com) створіть проєкт і додайте Android-застосунок з назвою пакета `org.tgwhisper.messenger`.
2. Вміст `google-services.json` збережіть у секреті репозиторію `GOOGLE_SERVICES_JSON`.
3. **Project settings → Service accounts → Generate new private key**. Цей файл завантажте лише на my.telegram.org, у розділ FCM credentials вашого застосунку. У репозиторій його не додавайте.
4. Зберіть і встановіть APK заново.

## Обмеження

- Лише 64-бітні ARM-телефони. Parakeet потребує інструкцій dotprod і fp16 (приблизно з 2018 року).
- Без власного Firebase push-сповіщення не працюють: увімкніть Keep-Alive Service і Background Connection та дозвольте застосунку роботу у фоні.
- Карти та покупки через Google Play можуть не працювати.
- Автооновлення немає. Щоб оновити Telegram, змініть `TELEGRAM_COMMIT` і `TINYASR_COMMIT` у `versions.env`; іноді доведеться правити й `patches/telegram.patch`.
- APK підписано загальнодоступним тестовим ключем із репозиторію Telegram. Встановлюйте лише власні збірки. Для поширення замініть ключ.

## Структура

| Шлях | Що там |
|---|---|
| `patches/telegram.patch` | зміни в коді Telegram |
| `patches/whisper.cpp.patch` | виправлення швидкості в libparakeet |
| `overlay/` | нові файли: модуль parakeet, `ParakeetAsr`, `VideoCaptions`, `SpeechBundle`, іконка |
| `scripts/prepare.py` | накладає все на чистий код Telegram |
| `test/run.sh` | перевірка Parakeet справжнім записом |
| `versions.env` | версії всього |

## Ліцензії

Код: GPL-2.0, як у Telegram. tinyasr і його моделі: Apache 2.0. Silero VAD і [whisper.cpp](https://github.com/ggml-org/whisper.cpp) (libparakeet): MIT. Parakeet Ultra: Moondream, на основі NVIDIA Parakeet TDT 0.6B v3, CC BY 4.0; використовується версія, стиснута до q4_K.
