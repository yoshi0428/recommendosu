# Deploying to a VPS

Step-by-step setup and maintenance guide for the production VPS (Layer7: AlmaLinux 9, 4 vCPU EPYC 7402, 8 GB RAM, 80 GB disk).

- Commands marked `local` run on your PC; all others run on the VPS as `yoshi0428`.
- The Spring Boot backend runs with `-XX:+UseG1GC -XX:+UseCompactObjectHeaders -Xms64m -Xmx512m` (plus periodic heap uncommit) and keeps the 3.10M-variant catalog in ~106 MiB of live heap (see [PERFORMANCE.md](PERFORMANCE.md)), with Docker `mem_limit` caps in `compose.production.yml` so it shares a 4–8 GB VPS comfortably.
- Audio previews stream from `b.ppy.sh/preview`, so the 170 GB of local audio files are not needed on the server.

Sections:
- One-time setup (steps 1–6)
- Recurring tasks: [Updating](#updating), [Copying a database to your PC](#copying-a-database-to-your-pc), [Pushing a recomputed recommender.db](#pushing-a-recomputed-recommenderdb)

---

## 1. Initial SSH access

Download Layer7's generated `ezdeploy` private key once and use it to install your own key (the noVNC console cannot paste text):

```bash
# local: save the panel key
mv ~/Downloads/<downloaded-file> ~/.ssh/layer7_ezdeploy
chmod 600 ~/.ssh/layer7_ezdeploy

# local: install your key (-f is required so ssh-copy-id doesn't skip it)
ssh-copy-id -f -i ~/.ssh/id_ed25519.pub -o IdentityFile=~/.ssh/layer7_ezdeploy -o IdentitiesOnly=yes root@<VPS_IP>

# local: verify your key works alone
ssh -o IdentitiesOnly=yes -i ~/.ssh/id_ed25519 root@<VPS_IP> 'echo OK'
```

## 2. User and firewall

Password logins are already disabled by cloud-init (`/etc/ssh/sshd_config.d/50-cloud-init.conf`). Root key login stays enabled intentionally.

```bash
# as root: create passwordless sudo user with your SSH key
useradd -m -G wheel yoshi0428
install -d -m 700 -o yoshi0428 -g yoshi0428 /home/yoshi0428/.ssh
cp /root/.ssh/authorized_keys /home/yoshi0428/.ssh/authorized_keys   # remove the ezdeploy-generated line from this copy
chown yoshi0428:yoshi0428 /home/yoshi0428/.ssh/authorized_keys && chmod 600 /home/yoshi0428/.ssh/authorized_keys
restorecon -R /home/yoshi0428/.ssh
echo 'yoshi0428 ALL=(ALL) NOPASSWD:ALL' > /etc/sudoers.d/91-yoshi0428 && chmod 440 /etc/sudoers.d/91-yoshi0428
visudo -cf /etc/sudoers.d/91-yoshi0428

# local: verify the new user
ssh yoshi0428@<VPS_IP> 'sudo -n whoami'
```

Install `firewalld` and configure rules offline first so SSH is allowed the moment it starts (note: Docker-published ports bypass firewalld, so only publish ports 80 and 443 via `compose.production.yml`):

```bash
sudo dnf -y install firewalld
sudo firewall-offline-cmd --add-service=ssh --add-service=http --add-service=https
sudo firewall-offline-cmd --remove-service=cockpit --remove-service=dhcpv6-client
sudo systemctl enable --now firewalld
sudo firewall-cmd --list-all   # services: http https ssh
```

## 3. Docker and tools

```bash
sudo dnf -y install dnf-plugins-core git rsync sqlite
sudo dnf config-manager --add-repo https://download.docker.com/linux/rhel/docker-ce.repo
sudo dnf -y install docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
sudo systemctl enable --now docker
sudo usermod -aG docker yoshi0428   # log out and back in to use docker without sudo
```

Docker CE leaves container SELinux labeling off by default, so bind mounts work without `:z`.

## 4. Repository, databases, and `.env`

```bash
git clone https://github.com/yoshi0428/recommendosu.git ~/recommendosu
```

Snapshot `catalog/recommender.db` (immutable catalog) and `catalog/app.db` (mutable runtime state) with `sqlite3 .backup` so copies stay consistent even while live. Do not upload `recommender.db.jcache` — the backend builds it automatically on first boot.

```bash
# local (from repo root): snapshot and upload databases + secrets
SNAP=$(mktemp -d)
mkdir -p "$SNAP/catalog"
sqlite3 -readonly catalog/recommender.db ".backup '$SNAP/catalog/recommender.db'"
sqlite3 -readonly catalog/app.db ".backup '$SNAP/catalog/app.db'"

rsync -a "$SNAP/" yoshi0428@<VPS_IP>:recommendosu/
rsync -a --chmod=600 .env yoshi0428@<VPS_IP>:recommendosu/.env
rm -r "$SNAP"

# VPS: verify integrity
cd ~/recommendosu
for f in catalog/recommender.db catalog/app.db; do echo "$f $(sqlite3 "$f" 'PRAGMA integrity_check')"; done
```

## 5. TLS certificate

Set this up before starting the stack — nginx will crash-loop without `/etc/letsencrypt/live/recommendosu.com/`.

```bash
sudo dnf -y install epel-release
sudo dnf -y install certbot
sudo mkdir -p /var/www/certbot
sudo systemctl enable --now certbot-renew.timer

# Reload nginx automatically after renewals
sudo mkdir -p /etc/letsencrypt/renewal-hooks/deploy
printf '%s\n' '#!/bin/sh' 'docker exec recommendosu-prod-nginx-1 nginx -s reload' \
  | sudo tee /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh
sudo chmod 755 /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh
```

Then install the certificate using one of the two options below:

**Option A: Copy from an existing server (zero downtime before DNS cutover):**

```bash
# local: preserves live/ symlinks and merges into /etc/letsencrypt
ssh root@<old-ip> 'tar -C /etc -czf - letsencrypt' | ssh root@<VPS_IP> 'tar -C /etc -xzf - && restorecon -R /etc/letsencrypt'
# or if the old server is your local PC:
sudo tar -C /etc -czf - letsencrypt | ssh root@<VPS_IP> 'tar -C /etc -xzf - && restorecon -R /etc/letsencrypt'
```

**Option B: Issue a fresh certificate (requires DNS already pointing to the VPS):**

```bash
docker compose -p recommendosu-prod -f compose.yml -f compose.production.yml stop nginx
sudo certbot certonly --standalone -d recommendosu.com --key-type ecdsa --agree-tos --register-unsafely-without-email
docker compose -p recommendosu-prod -f compose.yml -f compose.production.yml start nginx
sudo certbot reconfigure --cert-name recommendosu.com --webroot -w /var/www/certbot
```

Verify and test renewal once nginx and DNS are up (`--dry-run` uses staging):

```bash
sudo certbot certificates
docker compose -p recommendosu-prod -f compose.yml -f compose.production.yml restart nginx
sudo certbot renew --dry-run
```

## 6. Switching over

1. A day ahead, lower the DNS A record TTL (e.g. `300s`).
2. Confirm `/etc/letsencrypt/live/recommendosu.com/` is in place (step 5).
3. Start the stack with `--profile bot up --build -d` (see [Docker Commands](../README.md#docker-commands)).
4. Stop the new `bot` container until cutover so two bots don't answer with the same token.
5. Smoke-test before DNS changes: `curl --resolve recommendosu.com:443:<VPS_IP> https://recommendosu.com/`.
6. Stop the old stack (website + bot).
7. Re-sync `catalog/app.db` (and `recommender.db` if changed) using step 4 to capture the latest scores/sessions/links.
8. Restart `backend` and start `bot`.
9. Point the DNS A record to `<VPS_IP>` (add an AAAA record only if using IPv6).
10. Run `sudo certbot renew --dry-run` on the VPS.

If the site works elsewhere but not on your PC, check `/etc/hosts` and your router's local DNS for stale `recommendosu.com` entries.

---

## Updating

Always commit and push from your PC, then pull on the VPS (`.env` and `*.db` are gitignored):

```bash
cd ~/recommendosu
git pull --ff-only
docker compose -p recommendosu-prod -f compose.yml -f compose.production.yml build frontend backend && \
docker compose -p recommendosu-prod -f compose.yml -f compose.production.yml up -d --no-deps frontend backend
```

## Copying a database to your PC

Always snapshot with `sqlite3 .backup` on the VPS first (copying a live WAL database directly risks corruption):

```bash
# local (from repo root): snapshot on VPS, download, clean up
SNAP=$(ssh yoshi0428@<VPS_IP> 'D=$(mktemp -d) && sqlite3 -readonly ~/recommendosu/catalog/app.db ".backup $D/app.db" && echo "$D"')
rsync -az --progress "yoshi0428@<VPS_IP>:$SNAP/app.db" catalog/app.vps.db
ssh yoshi0428@<VPS_IP> "rm -r '$SNAP'"

# verify integrity
sqlite3 catalog/app.vps.db 'PRAGMA integrity_check'   # ok
```

To replace a local DB, stop anything using it, delete any `-wal`/`-shm` files, and move `catalog/app.vps.db` into place. Use the same steps with `catalog/recommender.db` if you need the catalog DB.

## Pushing a recomputed `recommender.db`

Upload only `catalog/recommender.db` — all user data lives in `catalog/app.db`, so swapping the catalog never touches player scores, sessions, feedback, or Discord links. On startup, the backend detects the new file fingerprint and rebuilds `recommender.db.jcache` automatically (~9s cold build, ~0.25s on later boots).

```bash
# local (from repo root): snapshot and upload under a temp name
SNAP=$(mktemp -d)
sqlite3 -readonly catalog/recommender.db ".backup '$SNAP/recommender.db'"
rsync -az --progress "$SNAP/recommender.db" yoshi0428@<VPS_IP>:recommendosu/catalog/recommender.new.db
rm -r "$SNAP"

# VPS: verify, swap while backend is stopped, restart
cd ~/recommendosu
sqlite3 catalog/recommender.new.db 'PRAGMA integrity_check'   # ok
docker compose -p recommendosu-prod -f compose.yml -f compose.production.yml stop backend
mv catalog/recommender.new.db catalog/recommender.db
rm -f catalog/recommender.db-wal catalog/recommender.db-shm
docker compose -p recommendosu-prod -f compose.yml -f compose.production.yml start backend
```
