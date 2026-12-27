# PitayaFlow smoke load

The `pitayaflow-smoke-load.js` suite exercises the health endpoint, multi-user registration and login, `/api/v1/auth/me`, public community/video reads, and an unauthenticated private-resource probe. It records k6's standard P50/P95/P99 and RPS metrics and fails when the error rate reaches 5% or P95 exceeds 1.5 seconds.

Run it against a running API with the k6 binary or the `grafana/k6` container.

```sh
PF_BASE_URL=http://127.0.0.1:18080 PF_VUS=10 PF_DURATION=60s k6 run evals/load/pitayaflow-smoke-load.js
docker run --rm --network host -e PF_BASE_URL=http://127.0.0.1:18080 -e PF_VUS=10 -e PF_DURATION=60s -v "$PWD:/work" grafana/k6 run /work/evals/load/pitayaflow-smoke-load.js
```

The script never fabricates performance readings. Redirect k6's JSON output to `evals/reports/` when retaining a run.
