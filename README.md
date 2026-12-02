# SMT + CISD Bot (EURUSD vs USDX)

Two parts:

| Part | Where it runs | What it does |
|---|---|---|
| `smt_cisd_signals.pine` | TradingView | Finds the setup (HTF sweep + SMT + CISD) and fires a JSON webhook alert |
| `bot/` (Java) | Your VPS | Receives the webhook, stores it in PostgreSQL, sends it to your Telegram bots, and can place the trade on Pepperstone cTrader |

```
TradingView alert ──HTTPS──> nginx/Caddy :443 ──> Java bot :9010 ──> Telegram bots (BotFather)
                                                        │
                                                        ├──> PostgreSQL (like_signals, like_trades)
                                                        └──> cTrader Open API (demo/live, optional)
```

---

## 1. The model (what the indicator checks)

| Chart timeframe (entry) | Higher-timeframe candle it watches |
|---|---|
| Daily | Monthly |
| 4H | Weekly |
| 1H | Daily |
| 15m | 4H |

EURUSD and USDX (Pepperstone) are negatively correlated. Within the current HTF candle, an **SMT** is when **exactly one** of the pair takes its previous HTF level:

| Setup | SMT (either way round) |
|---|---|
| **Sell EURUSD** | USDX takes its previous HTF **low** but EURUSD fails to take its previous HTF **high**, or EURUSD takes the **high** but USDX fails to take the **low** |
| **Buy EURUSD** | USDX takes its previous HTF **high** but EURUSD fails to take its previous HTF **low**, or EURUSD takes the **low** but USDX fails to take the **high** |

If both take their levels, there is no SMT.

**Entry (CISD):** while the SMT is active, an entry-timeframe candle **closes** through the open of the run of candles that made EURUSD's high (sell) or low (buy) of the current HTF candle.
**Stop:** beyond that high or low. **Target:** previous HTF low (sell) or high (buy).

Example: in May, USDX took April's low (97.595), but EURUSD failed to take April's high (1.18503). A daily CISD gave the sell, with the target at April's low (1.15042).

Only one buy and one sell per HTF candle. Signals fire on closed candles only (no repainting).

---

## 2. Telegram bots (BotFather)

You can use as many bots as you want. Each bot can post to several chats and can be limited to certain models.

1. In Telegram, open **@BotFather** → `/newbot` → pick a name → copy the **token**.
2. Get the chat ID:
   - **Private chat:** send your bot any message, then open `https://api.telegram.org/bot<TOKEN>/getUpdates` and copy `chat.id`.
   - **Group:** add the bot to the group, send a message there, then use the same `getUpdates` link. Group IDs start with `-`.
   - **Channel:** add the bot as an **admin**, post something, then use `getUpdates`. Channel IDs start with `-100`.
3. Add one `<BOT>` per bot in `conf.xml`:
   ```xml
   <BOT NAME="All signals" MODELS="ALL" ENABLED="YES">
     <TOKEN TYPE="PLAIN">123456789:AA...</TOKEN>
     <CHAT_IDS>123456789,-1001234567890</CHAT_IDS>
   </BOT>
   <BOT NAME="Swing" MODELS="MONTHLY,WEEKLY" ENABLED="YES"> ... </BOT>
   ```
   `MODELS` can be `ALL`, or any of `MONTHLY, WEEKLY, DAILY, 4H`.
4. Test it: `java -jar smt-cisd-bot.jar --test-telegram`. Every bot and chat should print `OK`.

What the bots send:
- 🟢/🔴 each signal with entry, SL, TP, RR and lots
- ✅ order filled (lots, risk, fill price), ⏭ not traded (with the reason), or ⚠️ order failed
- ✅ WIN / ❌ LOSS when the position closes, with net P/L and the bot's win rate so far
- 🚀 bot started, 🟢/🔴 cTrader connected/disconnected

---

## 3. Install the Java bot

**Needs:** Java 21, PostgreSQL, a VPS with a domain name (or a static IP), Maven to build.

```bash
cd bot
mvn package
```

The jar is `bot/target/smt-cisd-bot.jar`. Copy these to the server:
```
/opt/smt-bot/smt-cisd-bot.jar
/opt/smt-bot/conf.xml
```

`conf.xml` holds your secrets, so git ignores it. The repo ships the template `conf.example.xml`; `setup_db.sh` below copies it to `conf.xml` the first time (or run `cp conf.example.xml conf.xml`).

Create the database user **`bot`** (run once, from the `bot` folder):
```bash
sudo ./scripts/setup_db.sh
```
This script:
- creates the PostgreSQL user `bot` with a random 24-character password (LOGIN + CREATEDB, not a superuser);
- writes the username and password into `conf.xml` as `TYPE="PLAIN"`.

On its first start, the bot creates the `smt_bot` database (owned by `bot`) and its tables, and encrypts the password in conf.xml. After that, delete `conf.xml.bak`, which still has the password in plain text.

To choose your own password, or to point at a conf.xml elsewhere:
```bash
sudo ./scripts/setup_db.sh bot 'YourOwnPassw0rd' /opt/smt-bot/conf.xml
```
Running it again resets the password and updates conf.xml.

Edit `conf.xml`: webhook `SECRET`, Telegram bots. Leave `CTRADER ENABLED="NO"` for now. Then run:
```bash
cd /opt/smt-bot
java -jar smt-cisd-bot.jar
```

### conf.xml encryption
On every start, any value marked `TYPE="PLAIN"` (DB name, user and password, webhook secret, Telegram tokens, cTrader keys) is encrypted with AES-256 and rewritten as `TYPE="ENCRYPTED"`.
- The key is created at `files_storage/keys/app.key` next to conf.xml. **Back it up.** Without it, the encrypted values can't be read and you have to re-enter them as `PLAIN`.
- To change a value later, replace it with the new plain text and set `TYPE="PLAIN"` again.
- `java -jar smt-cisd-bot.jar --encrypt-only` encrypts and exits.

### Run as a service (systemd)
`/etc/systemd/system/smt-bot.service`:
```ini
[Unit]
Description=SMT CISD bot
After=network-online.target postgresql.service

[Service]
WorkingDirectory=/opt/smt-bot
ExecStart=/usr/bin/java -jar /opt/smt-bot/smt-cisd-bot.jar --conf /opt/smt-bot/conf.xml
Restart=always
RestartSec=5
User=smtbot

[Install]
WantedBy=multi-user.target
```
```bash
sudo systemctl enable --now smt-bot
```
```bash
journalctl -u smt-bot -f
```

### HTTPS in front (required)
TradingView only sends webhooks to ports **80/443**. Keep the bot on `127.0.0.1:9010` and put Caddy in front. Caddy gets the HTTPS certificate automatically. Example `/etc/caddy/Caddyfile`:
```
signals.yourdomain.com {
    reverse_proxy /api/rest/webhook/* 127.0.0.1:9010
}
```
Webhook URL: `https://signals.yourdomain.com/api/rest/webhook/tradingview`

`ALLOWED_IPS` is preloaded with TradingView's published webhook IPs. Keep `TRUST_PROXY_HEADER="YES"` when behind Caddy or nginx.

---

## 4. TradingView set-up

1. **Pine Editor** → paste `smt_cisd_signals.pine` → **Add to chart** on **PEPPERSTONE:EURUSD**.
2. Indicator settings:
   - USDX symbol: `PEPPERSTONE:USDX`
   - **Alert message format: JSON (webhook)**
   - **Webhook secret:** the same value as `<WEBHOOK><SECRET>` in conf.xml
3. **Create alert** → Condition: this indicator → **Any alert() function call** → Notifications: **Webhook URL** = the URL above.
4. One chart and one alert per model: EURUSD **D**, **4H**, **1H** and **15m**.

Webhooks need a paid TradingView plan.

---

## 4b. Free TradingView plan: email alerts instead of webhooks

Webhooks need a paid TradingView plan, but email alerts are free. TradingView emails each alert, with the indicator's JSON message inside, to your **TradingView account's email address**. The bot checks that mailbox over IMAP every 20 seconds, takes the signal out, marks the email read, and handles it exactly like a webhook: database, Telegram, cTrader.

With email you don't need the Cloudflare tunnel or HTTPS, because the bot only makes outgoing connections.

**Gmail set-up**
1. Find which email your TradingView account uses (TradingView → profile → Settings).
2. In that Google account, turn on **2-Step Verification**, then create an **App password** at <https://myaccount.google.com/apppasswords> (name it "SMT bot"). Google shows a 16-letter password once; that is the bot's `PASSWORD`, not your normal Gmail password.
3. In Gmail, create a filter: **From** `noreply@tradingview.com` → **Apply the label** `TradingView`. The bot then reads only that label.
4. If your Gmail settings show an **IMAP access** option (Settings → See all settings → Forwarding and POP/IMAP), make sure it is enabled.

**conf.xml:** one `<MAILBOX>` per TradingView account. If your conf.xml was created before this block existed, copy it from `conf.example.xml`:
```xml
<EMAIL_ALERTS ENABLED="YES">
  <POLL SECONDS="20"/>
  <MAX_SIGNAL_AGE SECONDS="600"/>

  <MAILBOX NAME="Me" ENABLED="YES">
    <HOST>imap.gmail.com</HOST>
    <PORT>993</PORT>
    <USERNAME TYPE="PLAIN">you@gmail.com</USERNAME>
    <PASSWORD TYPE="PLAIN">your-16-letter-app-password</PASSWORD>
    <FOLDER>TradingView</FOLDER>
    <FROM>tradingview.com</FROM>
  </MAILBOX>
</EMAIL_ALERTS>
```
The older single-mailbox form (HOST, USERNAME, … directly inside `EMAIL_ALERTS`) still works.

**More mailboxes / another person's TradingView account:** add another `<MAILBOX>` with its own NAME, USERNAME and app password. Give it its own `<SECRET TYPE="PLAIN">…</SECRET>` and have that person put the same value in *their* indicator's **Webhook secret**. Your main secret then stays private, and `ENABLED="NO"` on their mailbox stops their alerts without affecting yours. Without `<SECRET>`, a mailbox uses the `WEBHOOK` secret. All mailboxes feed the same Telegram bots, database and cTrader account. The same setup (model, timeframe, side, HTF candle) arriving from two accounts is handled once. To send them signals too, add their Telegram chat ID to a bot's `CHAT_IDS`.

**A person who needs their own trading account:** run a second copy of the bot for them, in its own folder with its own `conf.xml`, `DATABASE_NAME`, REST `PORT` and cTrader account.

Check each mailbox logs in. This changes nothing in the mailboxes:
```bash
java -jar target/smt-cisd-bot.jar --test-email
```

**TradingView alert:** in the alert's **Notifications** tab, tick **Send email** instead of Webhook URL. Everything else is the same (Condition: SMT-CISD → Any alert() function call; one alert per chart timeframe).

Email is slower than a webhook, so email signals may be up to `MAX_SIGNAL_AGE` (default 600 s) old before they are posted to Telegram without being traded. If the mailbox can't be read 3 times in a row, Telegram reports 🔴 Email alerts.

## 5. Auto-execution on Pepperstone cTrader (optional)

Turn this on only after the Telegram signals match how you trade. **Start with DEMO.**

1. Make sure you have a Pepperstone **cTrader** account (demo first).
2. Go to <https://openapi.ctrader.com> → sign in with your cTrader ID → **Applications** → **Add new app**. Wait for it to be **Active**, then copy the **Client ID** and **Secret**.
3. On that app, click **Playground** → authorise with your cTrader ID, choosing the **trading** scope → copy the **access token**.
4. Find your **ctidTraderAccountId** (not the login number). In the Playground, click **Get trading accounts**: it's the `ctidTraderAccountId` for your Pepperstone demo account.
5. Fill in conf.xml:
   ```xml
   <CTRADER ENABLED="YES" ENVIRONMENT="DEMO">
     <CLIENT_ID TYPE="PLAIN">...</CLIENT_ID>
     <CLIENT_SECRET TYPE="PLAIN">...</CLIENT_SECRET>
     <ACCESS_TOKEN TYPE="PLAIN">...</ACCESS_TOKEN>
     <ACCOUNT_ID>12345678</ACCOUNT_ID>
     <SYMBOL>EURUSD</SYMBOL>
   </CTRADER>
   ```
6. Restart. Telegram should say **🟢 cTrader DEMO connected**.

### How a trade is placed
1. Checks the model is listed in `EXECUTE_MODELS` and the alert is fresh (`MAX_SIGNAL_AGE`, default 180 s).
2. Checks that fewer than `MAX_OPEN_TRADES` bot positions (by `LABEL`) are open.
3. Reads the **live balance** and sizes the trade so the stop loss costs `RISK_PERCENT` (default 1%). Lots are rounded **down**. If even 0.01 lot would risk more than that, the trade is skipped.
4. Sends a **market order** with SL and TP at the same distance as the alert.
5. Once filled, it moves SL/TP to the **exact** alert levels (sweep extreme and opposite HTF level), as long as the fill is within `MAX_ENTRY_DRIFT_PIPS` of the alert price.
6. When the position closes, it records the P/L and sends WIN/LOSS to Telegram.

Duplicate alerts for the same HTF candle and side are ignored.

### Going live
Set `ENVIRONMENT="LIVE"`, use your live `ACCOUNT_ID` and an access token authorised for that account, then restart.

### Access token expiry
cTrader access tokens last about 30 days. When you get the token from the Playground, also copy the **refresh token** into `<REFRESH_TOKEN TYPE="PLAIN">`.

When the access token is rejected, the bot uses the refresh token to get a new pair. It saves both into conf.xml (encrypted), reconnects and posts 🔑 to Telegram.

If there's no refresh token, or the refresh fails, Telegram reports **🔴 cTrader disconnected**. Paste new tokens from the Playground as `TYPE="PLAIN"` and restart.

---

## 6. Database

| Table | Contents |
|---|---|
| `like_signals` | Every alert received, its status (`ALERTED`, `EXECUTED`, `SKIPPED`, `FAILED`) and the reason |
| `like_trades` | Every position the bot opened: lots, fill, SL/TP, risk, close price, net P/L |

Win rate query:
```sql
SELECT s.model,
       COUNT(*) FILTER (WHERE t.net_profit > 0)  AS wins,
       COUNT(*) FILTER (WHERE t.net_profit <= 0) AS losses,
       ROUND(100.0 * COUNT(*) FILTER (WHERE t.net_profit > 0) / NULLIF(COUNT(*), 0), 1) AS win_pct,
       SUM(t.net_profit) AS net
FROM like_trades t JOIN like_signals s ON s.id = t.signal_id
WHERE t.status = 'CLOSED'
GROUP BY s.model;
```

## 7. Endpoints
| Method | Path | |
|---|---|---|
| POST | `/api/rest/webhook/tradingview` | TradingView alerts (paid plan; free plan uses email, section 4b) |
| GET | `/api/rest/health` | Status, Telegram bot count, cTrader connection |

## 8. Settings reference (`<RISK>`)
| Setting | Default | |
|---|---|---|
| `RISK_PERCENT` | 1.0 | Of live balance, per trade (max 5) |
| `MAX_OPEN_TRADES` | 3 | Bot positions open at once |
| `ACCOUNT_CCY_PER_USD` | 1.0 | Leave 1.0 for a USD account |
| `EXECUTE_MODELS` | all four | Other models are only sent to Telegram |
| `MAX_ENTRY_DRIFT_PIPS` | 5 | See "How a trade is placed", step 5 |
