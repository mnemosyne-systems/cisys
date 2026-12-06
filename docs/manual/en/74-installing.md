\newpage

# Installing

This is the supported way to run [**cisys**][cisys] on one Linux host. The files are in `deploy/`.

* The backend runs on the host as a systemd user service of a dedicated `cisys` user, with rootless Podman for the builds.
* PostgreSQL, [Keycloak][keycloak] in production mode and Caddy run from `deploy/compose.yaml`, as root.
* Caddy terminates TLS and serves everything on one origin: the frontend at `/`, the backend at `/api` and Keycloak at `/auth`.

The builds still run repository code on this host, so only build trusted repositories. See the **Security** chapter.

## Requirements

* A Linux host with systemd, JDK 25, Podman, `podman-compose`, Maven and Node.js
* A DNS name for the host, with ports 80 and 443 reachable for the certificate

## Build

From a checkout of the repository, for example in `/opt/cisys/src`:

```sh
make package
sudo mkdir -p /opt/cisys
sudo rm -rf /opt/cisys/quarkus-app deploy/frontend
sudo cp -r target/quarkus-app /opt/cisys/
cp -r src/frontend/dist deploy/frontend
```

## The cisys user

```sh
sudo useradd --system --create-home cisys
sudo loginctl enable-linger cisys
```

Lingering keeps the user's systemd manager running, which the service and the build cgroups need. The user needs subordinate ids for rootless Podman; check `/etc/subuid` and `/etc/subgid`.

Create the master key as that user:

```sh
sudo -iu cisys java -cp '/opt/cisys/quarkus-app/app/*' ai.mnemosyne.cisys.CisysAdmin master-key -g
```

## Configuration

```sh
cp deploy/.env.example deploy/.env
chmod 600 deploy/.env
sudo install -d /etc/cisys
sudo install -m 640 -g cisys deploy/cisys.env.example /etc/cisys/cisys.env
```

Fill in `deploy/.env`, creating each secret with `openssl rand -base64 32`. In `/etc/cisys/cisys.env`, use the same `DB_PASSWORD` and `KEYCLOAK_ADMIN_CLIENT_SECRET`, and replace `ci.example.com` with `CISYS_DOMAIN`.

## Start

```sh
sudo deploy/up.sh
```

Keycloak imports the realm on the first start only. Change the realm later in the Keycloak admin console at `https://<domain>/auth/admin`, with the `KC_BOOTSTRAP_ADMIN_*` account. Caddy answers `403` there unless the request comes from a private network, such as the LAN or a VPN; change the `@admin` matcher in the `Caddyfile` to allow other addresses.

Then install and start the backend:

```sh
sudo -u cisys mkdir -p ~cisys/.config/systemd/user
sudo install -o cisys -g cisys deploy/cisys.service ~cisys/.config/systemd/user/cisys.service
sudo systemctl --user -M cisys@ daemon-reload
sudo systemctl --user -M cisys@ enable --now cisys
sudo journalctl _SYSTEMD_USER_UNIT=cisys.service -f
```

Open `https://<domain>`, sign in as `admin` with `CISYS_ADMIN_PASSWORD` and choose a new password. Add more users from the **Users** page.

## Upgrade

1. Back up the databases (see below).
2. Pull the new version and run `make package`.
3. Repeat the copy commands under **Build**.
4. Run `cd deploy && sudo podman-compose restart caddy`. Caddy keeps serving the directory it mounted at start, which the copy replaced.
5. Run `sudo systemctl --user -M cisys@ restart cisys`. Flyway migrates the database at startup.

## Backup

```sh
cd deploy
sudo podman-compose exec -T postgres pg_dump -U cisys -Fc cisys > cisys.dump
sudo podman-compose exec -T postgres pg_dump -U cisys -Fc keycloak > keycloak.dump
```

Build logs and artifacts are stored in the `cisys` database. Also keep `~cisys/.cisys/master.key`, `deploy/.env` and `/etc/cisys/cisys.env`.

## Hardening

* The API and the management interface (`/health`, `/metrics` on port `9000`) listen on `127.0.0.1` only.
* The Keycloak admin console at `/auth/admin` is reachable from private networks only; see **Start**.
* Builds cannot reach the host's own addresses through the egress proxy. If the public address of the domain is not on the host itself, for example behind NAT, do not allow the domain under **Settings > Network**.
