# DEPLOYMENT.md — App Deployment Guide

---

## device-service Deployment

### Automated deployment (Flux CD)

`device-service` is managed by **Flux CD**. Do not `kubectl apply` the manifests manually — Flux will overwrite any manual change within the next reconciliation interval (≤10 min).

**Deploying a new version:** Push to `main`. CI builds a new image with a `main-YYYYMMDDTHHmmss` tag. Flux detects it within 5 min, commits the updated tag to `k8s/deployment.yaml` in this repo, and the `Kustomization` applies the change to the cluster automatically.

**Rollout strategy (#67):** `RollingUpdate` with `maxSurge: 0` / `maxUnavailable: 1`, so the old pod starts terminating before the new one is created. This avoids an overlap in practice (the old pod drops MQTT within milliseconds of SIGTERM, the new one connects about 20 s after start) but does not guarantee it, because Kubernetes does not wait for the old process to exit. Two running pods would share the MQTT client id `device-service` (the broker drops one session, both auto-reconnect and take it from each other) and run two schedulers. Every rollout is therefore downtime for its startup time: typically about 45 to 95 s, more than 150 s under CPU contention (#60). `type: Recreate` would be equivalent but fails Flux's server-side apply (the API server's defaulted `rollingUpdate` block stays and is rejected together with `Recreate`).

**Pod security context (#85):** pod-level `runAsNonRoot` with numeric `runAsUser: 100` / `runAsGroup: 101` (the ids of the image's `appuser`; re-check them when the base image changes), `seccompProfile: RuntimeDefault`; container-level `allowPrivilegeEscalation: false`, `readOnlyRootFilesystem: true`, `capabilities.drop: [ALL]`. `/tmp` (a 64Mi disk-backed `emptyDir`) is the only writable path: Tomcat's work dir and `java.io.tmpdir` live there, and without it startup fails with `Unable to create tempDir`. Paho uses `MemoryPersistence`, InfluxDB writes are blocking without a disk buffer, and logs go to stdout. A new feature that writes elsewhere needs its own `emptyDir`. After merging a change to the security context, check `kubectl -n apps rollout status deploy/device-service --timeout=400s`; a stalled rollout means device-service is down until it is reverted (there is no old pod serving: see "Rollout strategy" above). If the new image is the cause, suspend the image automation first (`flux suspend image update device-service -n flux-system`), then commit the last known-good tag to `k8s/deployment.yaml` (or revert the PR, so CI builds a fixed image) and resume the automation only once the image policy selects a good tag; otherwise Flux selects the broken tag again. A broken manifest change is reverted in git; `kubectl rollout undo` does not stick, because Flux reapplies the manifest at its next reconcile.

**Checking status:**
```bash
flux get kustomizations -n flux-system          # reconciliation state
flux get image update -n flux-system            # last automation commit
kubectl rollout status deployment/device-service -n apps
```

**Forcing a reconciliation:**
```bash
flux reconcile kustomization device-service -n flux-system --with-source
```

**Suspending automation** (e.g. for an emergency image pin):
```bash
flux suspend image update device-service -n flux-system
# Commit and push the known-good tag to k8s/deployment.yaml while the automation stays suspended.
# Resume only once the image policy selects a good tag (a fixed image is built), otherwise
# Flux rewrites the tag to the broken image again:
flux resume image update device-service -n flux-system
```

### Manifests

```
k8s/deployment.yaml    — Deployment + ClusterIP Service (namespace: apps, ports: 8081 `http`, 8084 `metrics`)
k8s/kustomization.yaml — Kustomize base consumed by Flux
```

The `image:` line in `k8s/deployment.yaml` carries a `$imagepolicy` marker — Flux rewrites it on each automated update. Do not remove the marker comment.

### Health checks

- `startupProbe`: `GET /actuator/health` on port 8081, `failureThreshold: 60` x `periodSeconds: 5` = 300 s budget. JVM startup takes ~94 s at 1 CPU on the fastest node and can exceed 150 s under CPU contention on the 4-core node — the budget keeps >=2x margin (#60).
- `livenessProbe` / `readinessProbe`: same health endpoint, `periodSeconds: 10` / `5`, `failureThreshold: 3`.
- Resources: `limits.cpu: 1000m`, `requests.cpu: 100m`, `limits.memory: 512Mi`, `requests.memory: 256Mi`.

A pod that never reaches Ready and terminates with exit 143 (SIGTERM) roughly 5 min after start has exceeded this budget — check node CPU contention before raising it again.

Exit 137 (SIGKILL) is more ambiguous: it can be caused by an unhonoured SIGTERM (the process did not exit within `terminationGracePeriodSeconds`) or by an OOM kill, which sends SIGKILL directly without a prior SIGTERM. Check `kubectl describe pod <pod-name>` (Reason `OOMKilled` vs. the failed-startup-probe event) before assuming a startup timeout.

### Metrics

`GET /actuator/prometheus` answers without a token on port 8084 (`app.metrics.port`, Service port `metrics`) and nowhere else; every other path on 8084 is denied, and port 8081, which the tunnel routes, denies the metrics path (#68). Never add port 8084 to the tunnel. A future NetworkPolicy for device-service must admit Prometheus (namespace `monitoring`) on 8084.

The ServiceMonitor `monitoring/device-service` (job `device-service`) is in doemefu/homelab, `infra/playbooks/41_monitoring.yml`, and is applied by the owner. It sets `scrapeProtocols` without `PrometheusText1.0.0`, because Spring Boot 4.2 rejects the default `Accept` header of Prometheus 3.1.0 (doemefu/homelab#418). data-service answered it with 406; here the scrape should fail with 500 and one ERROR log entry each time, because `GlobalExceptionHandler` also handles that exception (from the source, not tested).

Next to the JVM, HTTP, Tomcat and HikariCP metrics of Spring Boot:

| Metric | Type | Meaning |
|--------|------|---------|
| `device_mqtt_connected` | Gauge | `1` while the MQTT client is connected to the broker, else `0` |
| `device_influx_write_failures_total` | Counter | Sensor measurements that could not be written to InfluxDB (details in the pod log) |

No label carries a device name, a user name or an IP address.

```bash
kubectl port-forward -n apps svc/device-service 8084:8084
curl -s http://localhost:8084/actuator/prometheus | grep '^device_'
```

### Required Kubernetes Secret

Create `device-service-secrets` before the first deployment:

```bash
kubectl create secret generic device-service-secrets \
  --namespace apps \
  --from-literal=db-username=<postgres-user> \
  --from-literal=db-password=<postgres-password> \
  --from-literal=mqtt-password=<mosquitto-backend-password> \
  --from-literal=influx-token=<influxdb-admin-token> \
  --from-literal=device-service-client-secret=<oidc-client-secret>
```

For auth-service client registration, store the same secret there with a Spring Security encoder prefix, e.g. `{noop}<oidc-client-secret>`.

> In production, create this secret via the SOPS-backed Ansible playbook rather than `kubectl create` — see the cluster-level DEPLOYMENT.md for the secrets pattern.

### Post-deploy verification

```bash
# Wait for rollout
kubectl rollout status deployment/device-service -n apps

# Check Flyway ran and MQTT connected
kubectl logs -n apps deployment/device-service | grep -iE "flyway|mqtt connected|subscribed"

# Check REST API is up
kubectl port-forward -n apps svc/device-service 8081:8081
curl -s http://localhost:8081/actuator/health
```

### Token audience and rollback floor (#81)

The API accepts only access tokens whose `aud` contains `https://device.furchert.ch` (homelab `docs/054-access-token-audiences.md`, step 2). auth-service issues that value since doemefu/homelab-auth-service#199.

- **While this is live, do not roll auth-service back behind that release**, not even for an unrelated reason: its tokens would lose the value and every call here would answer `401`. If it cannot be avoided, revert the audience change in this repo first and wait until it is live.
- After a rollout, open `https://furchert.ch/dashboard/devices` as an admin: the list loads.
- **Rollback:** revert the change, at any time. Tokens still carry the client id, so the previous release accepts them at once.

### External exposure (WebSocket / REST API)

The REST API and the WebSocket endpoint (`/ws`) are reachable through a Cloudflare Tunnel entry. furchert-ch calls the REST API server-side; no client uses `/ws` yet (a live view in `/dashboard` is deferred). Tunnel entry:

```yaml
- hostname: device.furchert.ch   # or your chosen hostname
  service: http://device-service.apps.svc.cluster.local:8081
```

WebSocket connections are proxied transparently by Cloudflare Tunnel. No additional configuration is needed. Browser clients must connect from an origin in `app.websocket.allowed-origins` (default `https://furchert.ch`) and send `Authorization: Bearer <access token>` on STOMP `CONNECT`; see [README § WebSocket](README.md#websocket).

The defaults are production values, so `k8s/deployment.yaml` sets neither `APP_WEBSOCKET_ALLOWED_ORIGINS` nor `APP_WEBSOCKET_REQUIRE_AUTH`. To disable CONNECT authentication, open a PR that adds `APP_WEBSOCKET_REQUIRE_AUTH=false` to the container `env` in `k8s/deployment.yaml` (or revert the change); `kubectl set env` does not stick because Flux reverts it on its next apply.

---

## Namespace Conventions

| Namespace        | Purpose                                                      | Notes                                      |
|------------------|--------------------------------------------------------------|--------------------------------------------|
| `platform`       | Cluster infrastructure (cert-manager, cloudflared, Traefik) | No app workloads                           |
| `longhorn-system`| Longhorn storage (Helm-Chart-Konvention)                    | No app workloads                           |
| `monitoring`     | Prometheus, Grafana, Alertmanager                           | No app workloads                           |
| `apps`           | All application workloads                                   | Resource limits required; no cluster-admin ServiceAccounts |

Do not create namespaces outside this list without explicit discussion (CLAUDE.md non-negotiable).

Create the `apps` namespace once before your first deployment:

```bash
kubectl create namespace apps
```

---

## Cloudflare Tunnel Ingress Pattern

Services in `apps` are exposed externally by adding an entry to the cloudflared ingress list in
`infra/playbooks/40_platform.yml`. No Kubernetes Ingress resource or TLS certificate is required —
TLS is terminated at the Cloudflare edge.

Cross-namespace access uses the cluster-internal FQDN:

```
http://<service-name>.<namespace>.svc.cluster.local:<port>
```

Example (app in `apps` namespace, port 8080):

```yaml
- hostname: myapp.furchert.ch
  service: http://myapp.apps.svc.cluster.local:8080
```

Add this entry to the ingress list in `infra/playbooks/40_platform.yml` (before the `http_status:404` fallback), then re-run the platform playbook — the playbook automatically restarts the cloudflared Pod via a rolling annotation update:

```bash
ansible-playbook infra/playbooks/40_platform.yml
```

> **Hinweis:** The cloudflared ingress PUT replaces the full list — always include all existing
> entries (SSH, Grafana, 404 fallback). The 404 fallback must be last.

For Traefik-based access (requires DNS pointing to the cluster's Traefik LoadBalancer IP and
a cert-manager certificate), see `examples/simple-deployment.yml`.

---

## StorageClass

Longhorn is the default StorageClass (RF=2, replicated across nodes). PVCs that do not specify
`storageClassName` use Longhorn automatically.

For scratch / non-replicated storage use `local-path` explicitly:

```yaml
storageClassName: local-path
```

> Longhorn volumes are accessible from any node and survive node failures. Use Longhorn for
> databases and stateful workloads. Use `local-path` only for ephemeral or node-local storage.

> **Note on Replication Factor:** With 2 active nodes (raspi5 + raspi4), RF=2 means one replica
> per node. If raspi4 goes offline, a RF=2 volume degrades to RF=1 until it comes back. This is
> expected and Longhorn will automatically rebuild when the node rejoins.

---

## Resource Limits

Resource limits are required for all workloads in the `apps` namespace (CLAUDE.md non-negotiable).

`device-service`'s deployed values, kept in sync with `k8s/deployment.yaml`:

```yaml
resources:
  requests:
    cpu: 100m
    memory: 256Mi
  limits:
    cpu: 1000m
    memory: 512Mi
```

The 1 CPU limit is what keeps JVM startup inside the 300 s `startupProbe` budget — a
tighter quota caused a chronic startup crash-loop on the 4-core node (#60, see
[Health checks](#health-checks)). A smaller non-JVM app should start well below this
and be sized from `kubectl top pods -n apps` after deploy.

---

## Multi-Architecture Requirements

The cluster runs ARM64 nodes (raspi5, raspi4) and will include amd64 nodes (mba1, mba2) post-M5.
**All container images must support both architectures** (`linux/arm64` and `linux/amd64`).

Check whether an image is multi-arch before using it:

```bash
docker buildx imagetools inspect <image>:<tag> | grep Platform
```

Expected output should include both:
```
Platform: linux/amd64
Platform: linux/arm64
```

Official images from Docker Hub (e.g., `postgres`, `nginx`, `redis`) are multi-arch.
Third-party or self-built images may not be — check before deploying.

If your app image only supports one architecture, add a `nodeSelector` to constrain scheduling:

```yaml
nodeSelector:
  kubernetes.io/arch: arm64
```

---

## Secrets for Apps

All secrets must be encrypted via SOPS before committing (CLAUDE.md non-negotiable).

### Adding an app secret

1. Open the secrets file for editing:
   ```bash
   sops infra/inventory/group_vars/all.sops.yml
   ```
2. Add your key:
   ```yaml
   myapp_db_password: "your-secret-value"
   ```
3. Save and close (SOPS re-encrypts automatically).

### Using the secret in a playbook

Inject via a `kubernetes.core.k8s` task (avoid writing secrets to values files):

```yaml
- name: myapp Secret anlegen
  kubernetes.core.k8s:
    kubeconfig: "{{ kubeconfig }}"
    definition:
      apiVersion: v1
      kind: Secret
      metadata:
        name: myapp-secret
        namespace: apps
      stringData:
        db-password: "{{ myapp_db_password }}"
  delegate_to: localhost
  no_log: true
```

Then reference in your Deployment:

```yaml
env:
  - name: DB_PASSWORD
    valueFrom:
      secretKeyRef:
        name: myapp-secret
        key: db-password
```

> **Never** put secret values directly in `cluster/values/*.yaml` or `examples/` files.

---

## Reference Manifests

Working examples are in `examples/`. Copy and adapt for your app.

| File | What it shows |
|------|---------------|
| [`examples/simple-deployment.yml`](examples/simple-deployment.yml) | Deployment + Service + Traefik IngressRoute with cert-manager TLS (letsencrypt-prod; requires DNS to Traefik IP) |
| [`examples/with-postgres.yml`](examples/with-postgres.yml) | App + Postgres + Longhorn PVC + Secret |
| [`examples/with-ingress-public.yml`](examples/with-ingress-public.yml) | Public exposure via Cloudflare Tunnel (no IngressRoute) |
| [`examples/helm-values-template.yml`](examples/helm-values-template.yml) | Starting point for custom Helm chart values |

All examples use:
- Namespace `apps`
- Multi-arch images
- Resource limits set explicitly (see [Resource Limits](#resource-limits))
- No hardcoded secrets (comments show where SOPS-backed values belong)

---

## Deploying Your App

### Prerequisites

Ensure `kubectl` is configured to talk to the homelab cluster:

```bash
export KUBECONFIG=~/.kube/homelab.yaml
kubectl get nodes  # should show raspi5 + raspi4 as Ready
```

> Add `export KUBECONFIG=~/.kube/homelab.yaml` to your `~/.zshrc` to make it permanent.

### Create the namespace (once)

```bash
kubectl create namespace apps
```

### kubectl apply workflow

1. **Apply your manifest:**
   ```bash
   kubectl apply -f your-app.yml
   ```

2. **Wait for rollout:**
   ```bash
   kubectl rollout status deployment/<your-app> -n apps
   ```

3. **Verify pods are Running:**
   ```bash
   kubectl get pods -n apps
   ```

See `examples/simple-deployment.yml` for a complete manifest to start from.

### Helm workflow

If your app uses a Helm chart, store your values in `cluster/values/<your-app>.yaml` and always pin the chart version.

1. **Add the chart repo (once):**
   ```bash
   helm repo add <repo-name> <repo-url>
   helm repo update
   ```

2. **Install or upgrade (same command for both):**
   ```bash
   helm upgrade --install <release-name> <repo>/<chart> \
     --namespace apps --create-namespace \
     -f cluster/values/<your-app>.yaml \
     --version <pinned-version>
   ```

3. **Verify:**
   ```bash
   helm list -n apps
   kubectl get pods -n apps
   ```

See `examples/helm-values-template.yml` as a starting point for your values file.

### Updating a running app

**Manifest-based** — edit your manifest, then re-apply:
```bash
kubectl apply -f your-app.yml
kubectl rollout status deployment/<your-app> -n apps
```

**Helm-based** — bump the version in your values file, then upgrade:
```bash
helm upgrade <release-name> <repo>/<chart> \
  --namespace apps \
  -f cluster/values/<your-app>.yaml \
  --version <new-version>
```

### Rollback

**Manifest-based:**
```bash
kubectl rollout undo deployment/<your-app> -n apps
```

**Helm-based:**
```bash
helm history <release-name> -n apps        # list revisions
helm rollback <release-name> <revision> -n apps
```

---

## Post-Deploy Verification

After deploying, verify:

```bash
# Pods are Running, not CrashLoopBackOff or Pending
kubectl get pods -n apps

# PVCs are Bound (if using Longhorn storage)
kubectl get pvc -n apps

# Resource usage is within limits
kubectl top pods -n apps

# Endpoint responds (for cluster-internal IngressRoute)
kubectl port-forward -n apps svc/<service-name> 8080:80
curl -s http://localhost:8080  # or the expected health path
```

For publicly exposed apps (Cloudflare Tunnel), verify the DNS entry is set and the tunnel shows the hostname as healthy:

```bash
# Check cloudflared pod is running with the updated ingress
kubectl logs -n platform deployment/cloudflared-cloudflare-tunnel-remote | tail -20
```

---

## App Troubleshooting

### CrashLoopBackOff
```bash
kubectl logs -n apps <pod-name> --previous
kubectl describe pod -n apps <pod-name>
```
Common causes: missing environment variables, wrong image, insufficient memory (OOMKilled).

### Pod stuck in Pending
```bash
kubectl describe pod -n apps <pod-name>
# Look for: Insufficient cpu/memory, No nodes matched NodeSelector
```
Common causes: resource requests exceed available capacity, or node affinity mismatch.

Check node capacity:
```bash
kubectl describe node raspi5 | grep -A 5 "Allocatable:"
kubectl describe node raspi4 | grep -A 5 "Allocatable:"
```

### PVC stuck in Pending
```bash
kubectl describe pvc -n apps <pvc-name>
```
Common causes: Longhorn not healthy, wrong storageClass name.

Check Longhorn status:
```bash
kubectl get pods -n longhorn-system
# Access Longhorn UI:
kubectl port-forward -n longhorn-system svc/longhorn-frontend 8080:80
# Open: http://localhost:8080
```

### ImagePullBackOff
```bash
kubectl describe pod -n apps <pod-name> | grep -A 5 "Events:"
```
Common causes: image name typo, private registry without imagePullSecret, image not available for arm64.

### Service not reachable via Cloudflare Tunnel
1. Verify the hostname entry is in the ingress list in `40_platform.yml`
2. Re-run: `ansible-playbook infra/playbooks/40_platform.yml`
3. Check cloudflared pod restarted and shows the hostname in logs
4. Verify DNS CNAME: `<hostname> → <tunnel-id>.cfargotunnel.com` (Proxy: enabled) in Cloudflare Dashboard
