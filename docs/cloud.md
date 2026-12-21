# Cloud: results API on Huawei Cloud

The phone sends each session's `result.json` to a small HTTPS service and can
ask it for model updates. Contract: `shared/contracts/results.openapi.yaml`.
Code: `cloud/api` (its own uv project), deploy files: `cloud/deploy`.

**Face images and video never go to the cloud.** The only things uploaded are
`result.json` (counts, times, flags; `session_result.schema.json`, no names)
and a random device id. Model files go the other way, cloud to phone.

## Architecture

```
phone ──HTTPS 443──> EIP 101.44.38.147 (NAT) ──> Flexus L "isabet-api" (TR-Istanbul, Ubuntu 22.04)
                                                   Caddy :443  (Let's Encrypt IP cert, shortlived)
                                                     └─ reverse_proxy 127.0.0.1:8000
                                                          isabet-api.service (uvicorn, 1 worker, user isabet)
                                                            └─ OBS bucket isabet-models (private)
                                                                 results/<device_id>/<yyyymmddTHHMMSSZ>-<id>.json
                                                                 models/<name>/<version>/{model_card.json, files}
                                                                 models/latest.json
admin ──SSH over Tailscale (root@isabet-api)──> same server (port 22 is not open to the internet)
```

- Only port 443 is open (Huawei security group + ufw). SSH only over Tailscale,
  as `root@isabet-api`: the Tailscale ACL allows only `root`.
- The service listens on 127.0.0.1:8000 only; Caddy terminates TLS.
- OBS credentials are a dedicated IAM user that can only List/Head/
  GetBucketLocation on the bucket and Get/Put/Delete objects in it. They live
  only in `/etc/isabet/obs.env` on the server (root, 600).
- API keys: the service stores only their sha256 (`ISABET_API_KEYS_SHA256`,
  comma-separated hex) and compares hashes in constant time. A key inside the
  APK can be extracted by anyone who has the APK, so it only keeps out casual
  traffic; what protects users is that nothing stored identifies them.

### Routes (summary; the YAML is the contract)

| Route | |
| --- | --- |
| `POST /v1/results` | `{device_id, result}` → 201 `{id, received_at}`. 400 schema error, 413 over 64 KiB, 401, 429 |
| `GET /v1/results?device_id=&limit=` | newest first, 1..100 (default 50) |
| `DELETE /v1/results?device_id=` | erase every result of the device, 204 |
| `GET /v1/models/latest` | presigned GET links (900 s) to the newest card and files of each model; 503 when `models/latest.json` is missing or malformed |
| `GET /v1/healthz` | `{ok: true}`, no auth, not rate limited |

### Hardening

- Body limit 64 KiB, twice: Caddy `request_body max_size` and the app (by
  `Content-Length` and while streaming).
- Rate limit per client in memory: token bucket, 30 requests at once, refilled
  at one every 2 s; failed auth counts too. The client is the TCP peer, or the
  last `X-Forwarded-For` hop only when the peer is 127.0.0.1 (Caddy). At most
  10 000 buckets are kept.
- Logs: method, path (no query string: it holds the device id), status, time,
  and an 8-hex hash of the client IP; stored/deleted lines carry an 8-hex hash
  of the device id. Never request bodies, keys or full device ids. uvicorn's
  access log is off and Caddy has no `log` directive for the same reason.
- Rejections name the field and the failed check, never the posted value.
- `/docs` and `/openapi.json` are off.
- The OBS SDK does not check TLS by default (`ssl_verify=False`); the service
  passes the system CA bundle.
- systemd: dedicated user `isabet`, `NoNewPrivileges`, `ProtectSystem=strict`,
  `PrivateTmp`, no capabilities, `@system-service` syscalls.

### models/latest.json

Written only by `cloud/api/tools/upload_model.py`:

```json
{
  "schema_version": 1,
  "models": {
    "uc": {
      "version": "0.1.0",
      "card": "models/uc/0.1.0/model_card.json",
      "files": {"onnx": "models/uc/0.1.0/uc.onnx"},
      "sha256": {"onnx": "<64 hex>"},
      "uploaded_at": "2026-12-20T14:30:05Z"
    }
  }
}
```

`files` and `sha256` have the same keys (`ms`, `onnx`), copied from the model
card. Every key must lie under `models/<name>/<version>/`, so the API can never
be made to sign a link to a result object. A published version is never
overwritten (raise the version in the card); old versions stay in the bucket
for rollback (`--allow-downgrade`). The phone checks `sha256` before it uses a
downloaded file.

## Why not FunctionGraph

FunctionGraph needs an API Gateway for an HTTPS trigger. In TR-Istanbul only a
dedicated API Gateway instance is available, about 0.78 USD/h (~570 USD/month);
the shared gateway was withdrawn on 2025-09-01. One Flexus L instance does the
whole job for about 9 USD/month.

## Cost

| Item | Per month |
| --- | --- |
| Flexus L instance (incl. EIP and traffic package) | ~9 USD |
| OBS storage (results are ~1 KB each, models a few MB) and requests | cents |
| Let's Encrypt, Tailscale (personal) | 0 |

## Install

Done once by the human at the server; agents never run these. Prerequisites
already in place: Caddy, ufw, Tailscale (`--netfilter-mode=nodivert`), and
`/etc/isabet/obs.env`.

SSH in as `root@isabet-api` (Tailscale host name; the Tailscale ACL lets in
only `root`). Shared Tailscale devices (e.g. Kammolukki) have no SSH access to
the server, so the server fetches the code from GitHub itself.

1. On the server, as root (`<branch>` is `main` once the PR is merged):

   ```bash
   # uv for root, once (skip if `command -v uv` finds it)
   curl -LsSf https://astral.sh/uv/install.sh | env UV_INSTALL_DIR=/usr/local/bin UV_NO_MODIFY_PATH=1 sh

   rm -rf /root/isabet-cloud && mkdir -p /root/isabet-cloud
   curl -fsSL https://github.com/neritantan/isabet/archive/refs/heads/<branch>.tar.gz \
     | tar -xz -C /root/isabet-cloud --strip-components=1

   # api.env once: the hash of each allowed key, and where to listen
   KEY=$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')
   echo "API key (give it to the phone build, then clear the terminal): $KEY"
   HASH=$(printf %s "$KEY" | sha256sum | cut -d' ' -f1); unset KEY
   install -m 600 -o root -g root /dev/null /etc/isabet/api.env
   printf 'ISABET_API_KEYS_SHA256=%s\nLISTEN=127.0.0.1:8000\n' "$HASH" > /etc/isabet/api.env

   /root/isabet-cloud/cloud/deploy/install.sh
   ```

   To update later, run the `rm`/`curl | tar` lines and `install.sh` again;
   `api.env` stays as it is.

   `install.sh` creates the `isabet` user, copies `shared/contracts` and
   `cloud/api` to `/opt/isabet/src`, makes `/opt/isabet/venv` (Python 3.12 from
   uv) from `uv.lock`, installs the systemd unit, replaces `/etc/caddy/Caddyfile`
   only if it differs (validated first, old copy kept as `.bak.<time>`),
   restarts the service and waits for `/v1/healthz`. Running it again updates.

2. Check, on the server (or anywhere with the repo and Python 3.10+):

   ```bash
   curl -s https://101.44.38.147/v1/healthz
   ISABET_API_URL=https://101.44.38.147 ISABET_API_KEY=<key> \
     /opt/isabet/venv/bin/python /opt/isabet/src/cloud/api/tools/cloud_smoke.py
   ```

   The smoke test posts a sample result under a fresh random device id, reads
   it back, deletes it and checks the list is empty; it prints only status codes.

Logs: `journalctl -u isabet-api -f`. Status: `systemctl status isabet-api caddy`.

### Publishing a model

The card comes from the card tool (`make model-card NAME=<name> MSLITE=<version>`,
`tools/card_from_info.py`), not from isabet-train's `model_info.json`; the
folder `$ISABET_DATA/models/<name>/` must hold `model_card.json` and the files it
names. Kammolukki holds no cloud key and has no SSH access to the server, so the folder
goes over Sadik's computer in two scp steps; the OBS keys stay on the server.

1. On Sadik's computer (Windows, PowerShell), in a working folder:

   ```powershell
   scp -r sadik@kammolukki:/srv/isabet-data/models/<name> .
   ssh root@isabet-api mkdir -p /root/models
   scp -r .\<name> root@isabet-api:/root/models/
   ```

2. On the server, as root: check first, then publish, then remove the copy:

   ```bash
   ( set -a; . /etc/isabet/obs.env; set +a
     /opt/isabet/venv/bin/python /opt/isabet/src/cloud/api/tools/upload_model.py /root/models/<name> --dry-run )
   # if the dry run looks right, the same without --dry-run:
   ( set -a; . /etc/isabet/obs.env; set +a
     /opt/isabet/venv/bin/python /opt/isabet/src/cloud/api/tools/upload_model.py /root/models/<name> )
   rm -rf /root/models/<name>
   ```

   The parentheses keep the OBS keys out of the login shell's environment.

3. Back on Sadik's computer, the local copy can go: `Remove-Item -Recurse .\<name>`.

Only the files named in the card are uploaded; `model_info.json` and anything
else in the folder stay behind.

It checks the card against `model_card.schema.json` and each file's sha256,
refuses an existing version or an older one, uploads files, then the card,
then rewrites `models/latest.json` (read-modify-write; run one upload at a time).

## Key rotation

Several keys can be valid at once, so rotation has no downtime:

1. Make a new key and its hash (as in Install), append the hash to
   `ISABET_API_KEYS_SHA256` in `/etc/isabet/api.env` (comma-separated),
   `sudo systemctl restart isabet-api`.
2. Ship the new key to the phone build.
3. When no client uses the old key, remove its hash and restart again.

OBS keys: make a new access key for the IAM user in the console, put it in
`/etc/isabet/obs.env`, restart, check with the smoke test, then delete the old
access key in the console. Keys never go into the repo, chat, PRs or logs.

## Two traps

**Tailscale and Huawei's DNS.** Huawei's internal DNS servers are at
100.125.x.x, inside Tailscale's CGNAT range 100.64.0.0/10. With the default
`--netfilter-mode=on`, Tailscale adds iptables rules that drop packets from that
range that do not come over `tailscale0`, so DNS answers are dropped: apt, ACME
and the OBS endpoint stop resolving. Run Tailscale with
`--netfilter-mode=nodivert` and let ufw protect the host (SSH allowed only in
on `tailscale0`). After a Tailscale upgrade or `tailscale up`, check the flag is
still set (`tailscale debug prefs | grep -i netfilter`) and that
`resolvectl query obs.tr-west-1.myhuaweicloud.com` works.

**Caddy default_sni.** Clients connect by IP, and a TLS ClientHello for an IP
carries no SNI. The EIP is NATed, so Caddy sees only its private address and
cannot match the site either. Without the global `default_sni 101.44.38.147`
Caddy has no certificate to offer and every handshake (Let's Encrypt's
TLS-ALPN-01 check included) fails.

## Certificate check (every 6 days)

The `shortlived` profile issues certificates valid for about 6 days; Caddy
renews them on its own, well before the end. If renewal breaks (DNS, port 443,
the ACME profile), the phone's HTTPS stops within days, so check:

```bash
echo | openssl s_client -connect 101.44.38.147:443 2>/dev/null | openssl x509 -noout -enddate
journalctl -u caddy --since "-7 days" | grep -iE "certificate obtained|renew|error"
```

`notAfter` should always be more than 2 days away. If not: check DNS (trap 1),
that port 443 is open in the security group and ufw, and `journalctl -u caddy`.
