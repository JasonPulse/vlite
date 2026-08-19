# Visionary VLite in a container

VLite 3.19.14 (`VLite_5K_3_19_14.jar`), run headless on Kubernetes. The vendor jar
is used unmodified; a ~90-line launcher replaces its Swing entry point.

## Why the stock jar won't containerise as-is

`Main-Class` is `com.vsiptv.VLite.MainJFrame` — a Swing `JFrame`. The embedded
Tomcat is started from its `windowOpened` event, so with no X display the JFrame
never opens and the web server never starts. `-Djava.awt.headless=true` doesn't
help; it makes construction throw instead.

Everything the web app needs is public static state, so `src/Boot.java` sets it and
starts the same Tomcat the GUI would have:

- `MainJFrame.PORT`, `PASSWORD`, `productString`, `websiteString`, `imageString`
  (the servlets pass these straight to the JSPs)
- `NetworkService.discoverNetworkInterfaces()` to populate the selected NIC
- `new Tomcat()` → `setPort` / `getHost().setAppBase(".")` / `addWebapp("/", ".")`

No X server, no VNC, no GUI. The jar stays pristine, so a new VLite release is a
file swap in `vendor/` plus a rebuild.

## The GUI popup, replaced

| GUI menu | Container equivalent |
|---|---|
| Network Interface | `VLITE_INTERFACE` env var (matches on NIC name or IP) |
| Port | `VLITE_PORT` env var |
| Password | `VLITE_DEVICE_PASSWORD` env var |

The NIC menu is **not** cosmetic — see Networking. The other two are read from
`Presets/port.txt` and `Presets/password.txt` on disk, which is why they were
settable without the GUI in the first place.

## Networking — the part that matters

Discovery is **multicast**, not broadcast. `EndpointService.discoverEndpoints()`:

1. binds a `MulticastSocket` to *one specific interface address*
2. sends `CMD=START&UNIT.ID=ALL&QUERY.ALL=TRUE&CMD=END` to `226.1.2.20:8000`
3. waits 3.2 s for **unicast** replies to that address and ephemeral port

So the container needs a real IP on the AV device VLAN. A default bridge/flannel
pod IP will not work — the multicast never reaches the wire and the replies have
nowhere to land. Two options:

- **macvlan via Multus** (recommended, and what `k8s/vlite.yaml` does). You already
  run Multus + Whereabouts and have this exact pattern in
  `runway/vlan-internal-static-clifthome`. The pod gets its own IP on the AV VLAN.
- **`hostNetwork: true`** — simpler, works if a node already sits on the AV VLAN.
  Costs you node port 8080 and pins the pod to that node.

With Multus the pod has **two** NICs: `eth0` (flannel) and `net1` (macvlan). VLite
selects whichever it enumerated *last*, which is not deterministic — hence
`VLITE_INTERFACE: "net1"`.

Everything after discovery is ordinary unicast HTTP from the pod to each device
(firmware POST to `/cgi-bin/handler.cgi`, thumbnails from `/thumb.jpg`), so those
just need routability. If the devices are on a different subnet than the macvlan
address, add the `sbr` CNI plugin as in your runway attachment, or the replies will
try to leave via the flannel default route.

macvlan gotcha: a macvlan child cannot talk to its own parent host's IP. Browse to
the UI from anywhere *except* the node running the pod.

## Firmware

Both images ship **inside the jar** (`META-INF/resources/binaries/E5x_web.e5x`,
`D5x_web.d5x`, both 3.19.14, ~25 MB total). `ConfigurationServlet`'s constructor
unpacks them to `./firmware_E` and `./firmware_D` on first request to `/config`,
so `/data` must be writable. Bulk update (`action=update_many`) spawns one POST
thread per endpoint against a pool capped at 680 connections.

**Upgrading firmware means upgrading the jar.** There's no way to load a different
firmware image into a given VLite build. See "Upgrading" below.

## Security

`User`'s static initialiser hardcodes the web UI logins:

    admin/admin   (ADMIN)
    user1/user1   (USER)
    user2/user2   (USER)

These are **not** configurable — `VLITE_DEVICE_PASSWORD` only sets the password
VLite presents *to the devices*. Do not put this behind a public ingress. Keep it
on the AV VLAN, or front it with forward-auth at Traefik.

Also worth knowing: Tomcat 7.0.57 (2014) is embedded and the CORS filter is
configured `*`. This is a LAN tool.

## Build and deploy

    ./build.sh

The tag is read out of the jar rather than passed in, so it can never drift from
the firmware the image actually carries. Your cluster is mixed arm64
(blackmage/bluemage/whitemage) and amd64 (redmage), so for a real deploy push
multi-arch:

    REGISTRY=ghcr.io/<you> ./build.sh

No registry? k3s can take the image straight into containerd on the target node:

    docker save vlite:3.19.14 | ssh redmage 'sudo k3s ctr images import -'

Then:

    kubectl -n vlite create secret generic vlite-device-credentials \
      --from-literal=password='<device admin password>'
    kubectl apply -f k8s/vlite.yaml

Edit before applying: the `vlan-av` master interface and address, and the
`nodeSelector`.

## Upgrading to a new VLite release

The jar is the firmware, so a firmware bump and an image bump are the same event.
Commit the new jar and CI does the rest:

    git rm vendor/VLite_5K_3_19_14.jar
    cp ~/Downloads/VLite-3.19.16.../VLite_5K_3_19_16.jar vendor/
    git add vendor/ && git commit -m "VLite 3.19.16" && git push

`.github/workflows/build.yml` then reads the version out of the jar, builds
multi-arch, smoke tests, and pushes `ghcr.io/<you>/vlite:3.19.16` (plus `latest`).
The job summary prints the rollout command. **Deploying is deliberately manual** —
CI never touches the cluster:

    kubectl -n vlite set image deploy/vlite vlite=ghcr.io/<you>/vlite:3.19.16

or bump the `image:` line in `k8s/vlite.yaml` and let ArgoCD sync it.

To build locally instead, `./build.sh` does the same thing without pushing.

Nothing else changes — no manifest edit beyond the tag, no PVC cleanup.

### How the tag is resolved

`version.sh` is the single source of truth, shared by `build.sh` and CI, so a
local build and a pushed image can never disagree. It reads
`META-INF/resources/binaries/E5x_web.ver` out of the jar — the same value
`VersionService.getServerVersion()` returns, so the tag is literally what the UI
reports and what a bulk update pushes. It refuses to produce a tag when:

- `vendor/` holds anything other than exactly one jar
- the encoder and decoder `.ver` files disagree
- the jar filename disagrees with the firmware inside it (a jar renamed
  `VLite_5K_3_19_16.jar` while still carrying 3.19.14 is a hard error)
- the result would not be a legal container image tag

All four verified by fault injection.

What else protects you:

- **API drift fails the build, not production.** `Boot.java` is compiled against the
  vendor jar, so if Visionary renames `MainJFrame.PASSWORD`, moves the Tomcat
  bootstrap, or changes `NetworkService`, `javac` fails in the build stage. You find
  out in seconds instead of watching a pod crashloop.
- **The build refuses to guess.** Two jars in `vendor/` is a hard error, so you
  cannot silently ship the old firmware because you forgot to delete it.
- **Stale firmware self-heals.** `ConfigurationServlet`'s constructor re-extracts
  `firmware_E`/`firmware_D` from the jar on every start, truncating what was there.
  Verified by corrupting both on a persistent volume and restarting: both came back
  at full size. The PVC never needs wiping on upgrade.
- **The running pod tells you what it will push.** First log line:

      [boot] bundled firmware  encoder=3.19.14  decoder=3.19.14

CI asserts that line matches the tag, so a mislabelled image fails the build.

Worth checking after the rollout: that log line matches the release you intended,
and the version in the UI footer agrees. Endpoints are only offered an update when
their reported version is *older* than the bundled one (`VersionService`
compares with Maven's `DefaultArtifactVersion`), so a bad tag shows up as devices
mysteriously not needing updates.

Roll back by pointing the tag at the previous image — the old jar pushes the old
firmware, and devices already flashed forward stay where they are. VLite will not
downgrade an endpoint.

## CI

`.github/workflows/build.yml` runs on pushes to `main` that touch `vendor/`,
`src/` or the `Dockerfile` (README-only commits don't rebuild), on PRs, and on
manual dispatch. It:

1. resolves the tag with `version.sh` (see above) and fails on any inconsistency
2. builds amd64 and smoke tests it — `/login` returns 200, the boot log reports the
   firmware version the tag claims, `admin/admin` authenticates, `/config` runs a
   discovery sweep, and both firmware images unpack
3. builds `linux/amd64,linux/arm64` and pushes to GHCR, tagged with the firmware
   version and `latest`

PRs build and test but never push. Auth is the built-in `GITHUB_TOKEN`, so there
are no secrets to configure.

**One-time setup.** Make the GHCR package public (Package → Settings → Change
visibility), or k3s won't be able to pull it. If you'd rather keep it private:

    kubectl -n vlite create secret docker-registry ghcr \
      --docker-server=ghcr.io --docker-username=<you> --docker-password=<PAT with read:packages>

and add `imagePullSecrets: [{name: ghcr}]` to the pod spec.

The vendor jar is committed rather than gitignored, since CI builds from it.

## Local smoke test

    docker run --rm -p 8080:8080 vlite:3.19.14

Discovery finds nothing over Docker's bridge, but the UI, login and JSP
compilation all work — enough to confirm the image is sound.

## Verified

Built and run on Docker 28.5.1 (arm64):

- clean startup, no X, Tomcat 7.0.57 on 0.0.0.0:8080
- `GET /login` renders, `POST /login` with admin/admin authenticates
- `/config` renders, discovery completes (0 devices — none on the bridge network)
- firmware images unpacked to `/data` (`firmware_D` 14 MB, `firmware_E` 10 MB)
- UI reports version 3.19.14
- firmware re-extracted after being corrupted on a persistent volume (upgrade path)
- `VLITE_INTERFACE` naming a nonexistent NIC exits 1 with a clear message
