# isabet-cloud-api

The results API on Huawei Cloud. Contract: `shared/contracts/results.openapi.yaml`.
Architecture, install and operations: `docs/cloud.md`.

```bash
uv sync --project cloud/api --locked
uv run --project cloud/api pytest cloud/api/tests
```
