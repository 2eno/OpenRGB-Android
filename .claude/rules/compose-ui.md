---
paths:
  - "app/src/main/**/*.kt"
  - "core/designsystem/src/main/**/*.kt"
---
# Compose UI
- UI text only via string resources (generated from `tools/strings_app.py`), never hardcoded.
- Screens live in `app/.../feature/<name>/`, shared pieces in `ui/common/` or
  `core/designsystem`; navigation in `ui/navigation/`.
- State via Hilt ViewModels and Flow; mind accessibility (the 200 % font layout is covered by
  a screenshot test).
