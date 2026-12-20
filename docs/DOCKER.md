# Docker & Operations

Day-to-day Docker Compose commands for both the local development stack and the production stack, plus logging and OAuth notes. For initial VPS provisioning and TLS setup, see [DEPLOYMENT.md](DEPLOYMENT.md).

## Helper Functions

Each stack uses a long `docker compose` prefix, so define these two helper functions in bash or zsh from the repo root (add them to `~/.bashrc` or `~/.zshrc` if you want them permanently):

```bash
# Local stack (runs containers as your UID/GID)
dc_local() { HOST_UID=$(id -u) HOST_GID=$(id -g) docker compose -p recommendosu-local -f compose.yml -f compose.local.yml "$@"; }

# Production stack (runs backend as your UID/GID)
dc_prod() { HOST_UID=$(id -u) HOST_GID=$(id -g) docker compose -p recommendosu-prod -f compose.yml -f compose.production.yml "$@"; }
```

## Local Stack & Dev Discord Bot

The local stack supports a separate dev Discord bot pointing at your local backend and `app.local.db`, scoped to your test server so it never clashes with the production bot's token:

1. Create a second Discord application (e.g. "recommendosu dev") in the [Discord developer portal](https://discord.com/developers/applications) and copy its token from Bot -> Reset Token.
2. Invite it to your test server via OAuth2 -> URL Generator (`bot` and `applications.commands` scopes).
3. Set `DEV_DISCORD_TOKEN` and `DEV_BOT_GUILD_ID` (right-click your test server with Developer Mode enabled -> Copy Server ID) in `.env`. Guild commands update instantly.

If `DEV_DISCORD_TOKEN` isn't set, the website still starts normally and only the dev bot exits. Note that links embedded in the dev bot's replies (like the footer and `/changelog` link) still point to `recommendosu.com`.

```bash
# Everything (website + dev bot)
dc_local --profile bot up --build -d

# Rebuild/recreate nginx first
dc_local build nginx && dc_local up -d --no-deps nginx

# Rebuild/recreate frontend and backend without touching nginx
dc_local build frontend backend && dc_local up -d --no-deps frontend backend

# Start or rebuild only the dev bot
dc_local --profile bot up --build -d --no-deps bot

# Soft stop/start to test the nginx restarting page
dc_local stop frontend backend
dc_local start frontend backend

# Follow logs (pass a service name like backend or bot to filter)
dc_local --profile bot logs -f

# Full shutdown
dc_local --profile bot down
```

## Production Stack & Discord Bot

The Discord bot (`bot/`) sits behind the `bot` profile, so commands without `--profile bot` leave it alone. It reaches the backend over the Compose network, which is why both must share `-p recommendosu-prod`.

Set `DISCORD_TOKEN` and `BOT_API_KEY` in `.env` (see `.env.example`), and restart `backend` whenever you change `BOT_API_KEY`. Production slash commands are registered globally (changes can take up to an hour to propagate), and `/link` records live in `app.db` (`discord_links` table). The local stack never touches `DISCORD_TOKEN`. Running two bots on the same token makes both reply to every command.

```bash
# Everything (website + bot)
dc_prod --profile bot up --build -d

# Website only
dc_prod up --build -d

# Rebuild/recreate nginx first
dc_prod build nginx && dc_prod up -d --no-deps nginx

# Rebuild/recreate frontend and backend without touching nginx
dc_prod build frontend backend && dc_prod up -d --no-deps frontend backend

# Start or rebuild only the bot
dc_prod --profile bot build bot && dc_prod --profile bot up -d --no-deps bot

# Rebuild backend and bot together (after changing BotController.java or shared/)
dc_prod --profile bot build backend bot && dc_prod --profile bot up -d --no-deps backend bot

# Soft stop/start to test the nginx restarting page
dc_prod stop frontend backend
dc_prod start frontend backend

# Stop/start only the bot
dc_prod --profile bot stop bot
dc_prod --profile bot start bot

# Logs
dc_prod logs -f
dc_prod --profile bot logs -f
dc_prod --profile bot logs -f bot

# Full shutdown
dc_prod down
dc_prod --profile bot down
```

## Logging

The backend logs through SLF4J / Logback (configured in `backend/src/main/resources/application.yml`). Set `LOG_LEVEL` to change verbosity (default `INFO`).

In production (`compose.production.yml`), logs also write to `logs/backend.log` (`LOG_FILE=/app/logs/backend.log`), rotating at 10 MB and keeping up to 5 archived files. The local stack logs to stdout (`docker compose logs`). Outside Docker Compose, you can point `LOG_FILE` at any path.

## Clearing Docker Cache

```bash
docker builder du
docker builder prune -a
docker builder du
docker system df
```

## OAuth Redirect Tip

If osu! OAuth login breaks after a change, check `OSU_REDIRECT_URI` in `.env.local` or `.env.production` and make sure it matches your osu! OAuth application settings:

![Example](./res/oauth-example.png)
