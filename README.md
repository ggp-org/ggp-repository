# ggp-repository

Game rulesets catalog, metadata API, visualization host, and browser UI powering `games.ggp.org`.

## Architecture

- **Backend:** Java 21 + Javalin 6.3.0 (`org.ggp.repository.RepositoryServer`) on App Engine Standard Gen 2 (`app.yaml`, `java21`)
- **Frontend:** React 19 + Vite 6 + TypeScript (`ui/`), consuming the shared `@ggp/ui` package from `ggp-org/ggp-website`
- **Game definitions:** Curated rulesets, stylesheets, and interactive UIs live in `war/root/` (preserved from the original repository)
- **Features:** Catalog API (`/api/catalog`), similarity scoring, interactive sample match replays, dark-mode theme, and custom HTML 404 responses

## Local Development & Deployment

With sibling repositories (`ggp-appengine`, `ggp-website`, `ggp-base`) checked out alongside:

```bash
# Build UI + staged Java runtime
../ggp-appengine/tools/ggp build repository

# Run Java tests
../ggp-appengine/tools/ggp test repository

# Deploy
../ggp-appengine/tools/ggp deploy repository
```

Legacy pre-modernization code is preserved at tag `legacy-gae-java7`.
