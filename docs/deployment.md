# Deploying on AWS EC2 (t3.micro) with systemd

> Status: these steps and unit files were written to match the project but **have not been executed on a real EC2
> instance yet**. Follow them, fix anything that differs on your AMI, and record what you changed here. A checklist
> to verify the result is at the end.

Target: one small Linux instance running the gateway (public, port 8080) and three demo backends (8081-8083, private).
A t3.micro has 1 GiB of RAM, so every JVM gets a small fixed heap (`-Xmx128m`).

## 1. Create the instance

| Setting | Value |
| --- | --- |
| AMI | Amazon Linux 2023 (commands below use `dnf`; on Ubuntu use `apt`) |
| Type | t3.micro |
| Storage | default 8 GiB is enough |
| Key pair | create one and keep the `.pem` safe |

### Security group (this is your firewall, the most important security setting)

| Type | Port | Source | Why |
| --- | --- | --- | --- |
| SSH | 22 | **My IP only** | never open SSH to the world |
| Custom TCP | 8080 | 0.0.0.0/0 | the gateway: the only public port |
| (nothing) | 8081-8083 | not opened | demo backends are reachable only from the instance itself (`localhost`) |

The admin API shares port 8080, so a security group cannot hide it by path. Protect it with: a long random
`GATEWAY_ADMIN_APIKEY` **and** `GATEWAY_ADMIN_ALLOWEDIPS=<your public IP>` (see `deploy/gateway.env.example`).
For HTTPS put the gateway behind an AWS load balancer or a TLS-terminating reverse proxy; the admin key travels
in a header and must not cross the internet in clear text.

## 2. Install Java 21 and create a service user

```bash
sudo dnf install -y java-21-amazon-corretto-headless
java -version                                   # must say 21

sudo useradd --system --home /opt/mini-gateway --shell /sbin/nologin minigw
sudo mkdir -p /opt/mini-gateway /etc/mini-gateway
sudo chown minigw:minigw /opt/mini-gateway
```

A dedicated, login-less user means that if the gateway is compromised it cannot do anything else on the machine.

## 3. Build locally and copy the jars

On your laptop (PowerShell):

```powershell
.\mvnw.cmd clean verify
scp -i my-key.pem gateway\target\gateway-0.0.1-SNAPSHOT.jar          ec2-user@<public-ip>:/tmp/gateway.jar
scp -i my-key.pem demo-backend\target\demo-backend-0.0.1-SNAPSHOT.jar ec2-user@<public-ip>:/tmp/demo-backend.jar
scp -i my-key.pem deploy\systemd\gateway.service "deploy\systemd\demo-backend@.service" deploy\gateway.env.example ec2-user@<public-ip>:/tmp/
```

On the server:

```bash
sudo mv /tmp/gateway.jar /tmp/demo-backend.jar /opt/mini-gateway/
sudo chown minigw:minigw /opt/mini-gateway/*.jar
sudo mv /tmp/gateway.service "/tmp/demo-backend@.service" /etc/systemd/system/
```

## 4. Configure secrets

```bash
sudo cp /tmp/gateway.env.example /etc/mini-gateway/gateway.env
sudo nano /etc/mini-gateway/gateway.env          # set GATEWAY_ADMIN_APIKEY (openssl rand -hex 32) and ADMIN_ALLOWEDIPS
sudo chown root:minigw /etc/mini-gateway/gateway.env
sudo chmod 640 /etc/mini-gateway/gateway.env     # not readable by other users
```

The default `application.yml` already points to `http://localhost:8081..8083`, so no backend configuration is needed.

## 5. Start everything

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now demo-backend@8081 demo-backend@8082 demo-backend@8083
sudo systemctl enable --now gateway
systemctl status gateway demo-backend@8081 --no-pager
```

`demo-backend@8081` is one instance of the template unit; the text after `@` becomes `%i` and is passed to the jar
as its port argument. `enable` makes it start on every boot, `--now` starts it immediately.

## 6. Memory: why `-Xmx128m` and what it does not cover

| Flag | Purpose |
| --- | --- |
| `-Xms128m -Xmx128m` | fixed heap size: no growth and no surprises |
| `-XX:+UseSerialGC` | one GC thread, smallest footprint for a tiny heap |
| `-XX:MaxMetaspaceSize=96m` | cap for class metadata (non-heap) |
| `-Xss512k` | smaller stack for platform threads (virtual threads use heap, not these stacks) |

The heap is only **part** of a JVM's memory: metaspace, code cache, thread stacks and native buffers come on top, so
the real resident size is larger than 128 MB. With four JVMs on 1 GiB, measure instead of guessing:

```bash
free -m
ps -o pid,rss,cmd -C java
```

If memory is tight add a swap file (cheap insurance against the Linux OOM killer):

```bash
sudo dd if=/dev/zero of=/swapfile bs=1M count=1024 && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
```

Alternatives if it still does not fit: run 2 demo backends instead of 3, or lower their heap to 96m.

## 7. Verify (post-deployment checklist)

From your laptop:

```powershell
curl.exe http://<public-ip>:8080/api/hello                 # backend id rotates 8081 -> 8082 -> 8083
curl.exe -i http://<public-ip>:8080/admin/backends         # expect 401 (no key) or 403 (IP not allowed)
curl.exe http://<public-ip>:8081/api/hello                 # expect: connection refused / timeout (port closed)
curl.exe -H "X-Admin-Key: <key>" http://<public-ip>:8080/admin/metrics
```

Then run the failure demo (this is what you show in an interview):

```bash
sudo systemctl stop demo-backend@8082          # a few requests fail, then the gateway routes around it
sudo journalctl -u gateway -f                  # watch "Ejecting backend-2" / "UNHEALTHY" / later "HEALTHY again"
sudo systemctl start demo-backend@8082         # it is brought back automatically
```

- [ ] `java -version` shows 21
- [ ] gateway and 3 backends are `active (running)` after a reboot (`sudo reboot`, then `systemctl status`)
- [ ] only port 8080 (and 22 from your IP) is reachable from outside
- [ ] admin API answers only with the key (and only from the allowed IP)
- [ ] killing a backend does not break clients; restarting it restores it
- [ ] real numbers measured with the load tester are written into the README benchmark table

## 8. Operating it

| Task | Command |
| --- | --- |
| Logs | `sudo journalctl -u gateway -f` (add `--since "10 min ago"`) |
| Restart after config change | `sudo systemctl restart gateway` |
| Deploy a new version | copy the jar to `/tmp`, `sudo mv` into `/opt/mini-gateway/`, `sudo systemctl restart gateway` |
| Change settings without redeploy | edit `/etc/mini-gateway/gateway.env` and restart |
| Change limits/algorithm live | `PUT /admin/lb`, `PUT /admin/ratelimit` (lost on restart) |

Run the load tester from **another** machine (your laptop or a second instance), not on the same t3.micro: it would
compete with the gateway for CPU and memory and make the numbers meaningless. Note that t3 instances have CPU credits;
a long test can be throttled when credits run out, so record the instance type and test length with every result.
