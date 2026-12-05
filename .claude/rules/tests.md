---
paths:
  - "**/src/test/**/*.kt"
  - "**/src/testFixtures/**/*.kt"
---
# Tests
- Protocol and effect tests run on the JVM; fixtures come from real server packets
  (`tools/capture_fixtures.py`, `openrgb-sdk/src/testFixtures`).
- ViewModel tests use `MainDispatcherRule`; app tests run offline with Robolectric.
- Without `OPENRGB_TEST_SERVER`, tests must not use the network beyond localhost.
