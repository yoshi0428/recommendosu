# Connecting to the VPS

Quick guide to SSH into the production VPS from a new Windows 11 or Linux PC.
For server setup, updates, and database backups, see [DEPLOYMENT.md](DEPLOYMENT.md).

| Item | Value |
| --- | --- |
| Address | `<VPS_IP>` |
| Port | `22` |
| User | `yoshi0428` (passwordless `sudo`) |
| Root | `root` (key login only) |
| Password login | Disabled |
| Project path | `/home/yoshi0428/recommendosu` |

## 1. Install SSH and generate a key

Run these on the new PC. If `~/.ssh/id_ed25519` already exists, answer `n` to avoid overwriting a key used by other servers.

**Windows 11 (PowerShell):**

```powershell
# Check if SSH is installed; if not, run the next line as Administrator
ssh -V
Add-WindowsCapability -Online -Name OpenSSH.Client~~~~0.0.1.0

# Create a key (accept default path) and print the public key
ssh-keygen -t ed25519 -C "new-pc"
Get-Content "$env:USERPROFILE\.ssh\id_ed25519.pub"
```

**Linux:**

```bash
# Install OpenSSH if needed
sudo dnf install openssh-clients   # Fedora / AlmaLinux
sudo apt install openssh-client    # Debian / Ubuntu
sudo pacman -S openssh             # Arch

# Create a key (accept default path) and print the public key
ssh-keygen -t ed25519 -C "new-pc"
cat ~/.ssh/id_ed25519.pub
```

## 2. Authorize the key on the VPS

Since password login is disabled, pick whichever option fits your situation.

### Option A: Copy from a PC that already has access

Copy `id_ed25519.pub` from the new PC to the old PC as `new-pc.pub`, then run:

```bash
# Linux (old PC)
ssh-copy-id -f -i new-pc.pub yoshi0428@<VPS_IP>
```

```powershell
# Windows PowerShell (old PC)
Get-Content new-pc.pub | ssh yoshi0428@<VPS_IP> "(echo; tr -d '\r') >> ~/.ssh/authorized_keys"
```

### Option B: Restore a backed-up private key

Skip step 1 and place your existing `id_ed25519` in `.ssh/` (rename any existing one first), then lock down permissions:

```powershell
# Windows PowerShell
$key = "$env:USERPROFILE\.ssh\id_ed25519"
icacls $key /inheritance:r
icacls $key /grant:r "${env:USERNAME}:F"
```

```bash
# Linux
chmod 700 ~/.ssh && chmod 600 ~/.ssh/id_ed25519
```

### Option C: No working PC or key backup (Layer7 recovery)

Download the panel's `ezdeploy` private key from Layer7 (works only if its `ezdeploy-generated` line is still in `/root/.ssh/authorized_keys`), save it as `layer7_ezdeploy` in `.ssh/`, set permissions like Option B, and push your new public key:

```powershell
# Windows PowerShell
Get-Content "$env:USERPROFILE\.ssh\id_ed25519.pub" | ssh -o IdentitiesOnly=yes -i "$env:USERPROFILE\.ssh\layer7_ezdeploy" root@<VPS_IP> "(echo; tr -d '\r') >> /home/yoshi0428/.ssh/authorized_keys"
```

```bash
# Linux
cat ~/.ssh/id_ed25519.pub | ssh -o IdentitiesOnly=yes -i ~/.ssh/layer7_ezdeploy root@<VPS_IP> '(echo; cat) >> /home/yoshi0428/.ssh/authorized_keys'
```

If that key is refused, use Layer7's noVNC console (no paste, requires an account password) or contact Layer7 support.

## 3. Connect and verify

```bash
ssh yoshi0428@<VPS_IP>
```

On the first connection, verify the server fingerprint against your private notes (`docs/CONNECT.local.md`) before typing `yes`.

Once logged in, verify sudo and the running stack:

```bash
sudo -n whoami   # root
cd ~/recommendosu
docker compose -p recommendosu-prod -f compose.yml -f compose.production.yml --profile bot ps
```

## 4. Optional SSH shortcut

Add a `recommendosu` alias so you can run `ssh recommendosu` (and use it in VS Code Remote - SSH):

```powershell
# Windows PowerShell
Add-Content -Encoding ascii "$env:USERPROFILE\.ssh\config" @"

Host recommendosu
    HostName <VPS_IP>
    User yoshi0428
    IdentityFile ~/.ssh/id_ed25519
    IdentitiesOnly yes
"@
```

```bash
# Linux
cat >> ~/.ssh/config <<'CONFIG'

Host recommendosu
    HostName <VPS_IP>
    User yoshi0428
    IdentityFile ~/.ssh/id_ed25519
    IdentitiesOnly yes
CONFIG
chmod 600 ~/.ssh/config
```

Do not edit tracked files directly on the VPS, or `git pull --ff-only` will fail.

## Copying files

```bash
scp file.txt yoshi0428@<VPS_IP>:/tmp/   # upload
scp yoshi0428@<VPS_IP>:/tmp/file.txt .  # download
```

Never copy a live SQLite database with `scp`. Use the `sqlite3 .backup` snapshot workflow in [DEPLOYMENT.md](DEPLOYMENT.md#copying-a-database-to-your-pc) (via WSL on Windows).

## Revoking an old PC's key

Run these on the VPS, keeping a second SSH session open until step 4 succeeds:

1. List keys and comments: `ssh-keygen -lf ~/.ssh/authorized_keys`.
2. Remove the old line from `~/.ssh/authorized_keys` (`nano ~/.ssh/authorized_keys`).
3. Remove it from root too if present (`sudo nano /root/.ssh/authorized_keys`).
4. Open a fresh SSH connection from your current PC to confirm login still works.

## Troubleshooting

| Error | Likely cause & fix |
| --- | --- |
| `Permission denied (publickey...)` | Key not on VPS or wrong key offered. Run `ssh -v yoshi0428@<VPS_IP>` to inspect. |
| `UNPROTECTED PRIVATE KEY FILE!` | Permissions are too open. Re-run the `chmod` / `icacls` step from Option B. |
| `REMOTE HOST IDENTIFICATION HAS CHANGED!` | Host key changed. Run `ssh-keygen -R <VPS_IP>` only if you reinstalled the VPS; otherwise stop. |
| `Connection timed out` | VPS is down or port 22 is blocked. Check the Layer7 panel or try another network. |
| `Connection refused` | VPS is up but SSH is not running. Reboot from the Layer7 panel. |
