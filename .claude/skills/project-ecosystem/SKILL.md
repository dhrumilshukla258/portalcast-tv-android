---
name: project-ecosystem
description: Use when a change here might need mirroring in portalcast-server, when deciding whether to share code/UI with portalcast-webui, or when asked how this repo relates to its sibling repos.
---

This repo is the native Android TV client of three public repos:
[portalcast-server](https://github.com/dhrumilshukla258/portalcast-server) (the API),
[portalcast-webui](https://github.com/dhrumilshukla258/portalcast-webui) (the web app, the reference client) and this one.

- The app talks to the server over `/api/v2/*` and signs in with the server's own user system: device-code pairing (primary) or email/password with `clientType:"tv"`.
- `data/model/` must match `docs/api-contract.md` and the web app's `src/api/types`; nothing enforces that across repos. Check any server-side change to an `/api/v2` shape against both. See the `data-layer` skill.
- Same features, same behaviour as the web app: Search, Discover selectors and badges, episode rows and names, Continue Watching, progress rows (contract section 6). Change one, mirror the other. The UI code is not shared.
- Do not port web components here: the web UI was tried on an Android TV in a browser and was unintuitive with a d-pad. This app is a purpose-built 10-foot Compose-for-TV UI.
- A `cmd` may be sealed by the server (`sealed:...`): pass it back to movie-link as is, never play or log it.
- Logo and brand kit: `portalcast-webui/brand`. Design system: `portalcast-webui/docs/design-system.md` (one copy).

Other skills in this repo: `data-layer`, `app-structure`.
