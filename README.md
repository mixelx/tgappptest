## Telegram Mini App: Wallet (TON/USDT) + Монетка + Вывод (MVP)

Это **MVP** Telegram Mini App (WebApp) со:

- **подключением кошелька через TON Connect**
- **пополнением** (TON через TonConnect транзакцию; USDT — MVP режим)
- **игрой “орёл/решка”** (2× payout)
- **выводом** (создание заявки; исполнение вывода не реализовано)

В репозитории:

- `src/` — Java HTTP сервер (без зависимостей)
- `web/` — фронтенд Mini App (HTML/CSS/JS)

## Запуск локально (Windows)

Откройте PowerShell в корне проекта:

```powershell
mkdir bin -ErrorAction SilentlyContinue
javac -d bin src\*.java
java -cp bin App
```

Если команда `javac` **не найдена**, значит установлен только JRE. Нужно поставить **JDK**:

- Рекомендация: Temurin (Adoptium) JDK 17 или 21
- После установки: перезапустите терминал и убедитесь, что работает:

```powershell
javac -version
java -version
```

Откройте в браузере:

- `http://localhost:8080/`

Переменные окружения:

- `PORT` — порт (по умолчанию `8080`)
- `WEB_ROOT` — путь к статике (по умолчанию `web`)
- `RECEIVER_TON_ADDRESS` — адрес, куда отправлять TON при пополнении (по умолчанию placeholder)

## Как открыть как Telegram Mini App

MVP можно открыть прямо в браузере, но полноценный UX будет в Telegram.

- **BotFather** → создайте бота
- **BotFather** → создайте Web App / Mini App и укажите URL вашего хоста
  - для реального Telegram нужен **HTTPS**, локальный `http://localhost` подойдёт только для разработки

## Деплой на Fly.io (быстро)

1) Установите `flyctl`, залогиньтесь и создайте приложение:

```powershell
fly auth login
fly launch
```

2) Задайте адрес получения TON (чтобы пополнение отправляло вам):

```powershell
fly secrets set RECEIVER_TON_ADDRESS="EQ..."
```

3) Деплой:

```powershell
fly deploy
```

4) Проверьте, что манифест доступен по HTTPS (иначе TON Wallet покажет “ошибка манифеста”):

- `https://<ваш-домен>.fly.dev/tonconnect-manifest.json`
- `https://<ваш-домен>.fly.dev/icon.svg`

## Важные оговорки MVP (безопасность/финансы)

Сейчас баланс/игра/вывод — **не финансовая система**, а демонстрация UX:

- Балансы хранятся **в памяти** сервера.
- `POST /api/topup/confirm` в MVP **просто начисляет** баланс после “Я отправил”.
- USDT (Jetton) требует реализации **jetton transfer** и/или **on-chain верификации** депозита.

Если хотите — следующим шагом добавлю:

- верификацию Telegram `initData` (HMAC) на сервере
- реальную проверку депозита в TON/USDT через провайдера (tonapi/toncenter)
- очередь заявок на вывод + подписание/отправку транзакций с “горячего” кошелька
