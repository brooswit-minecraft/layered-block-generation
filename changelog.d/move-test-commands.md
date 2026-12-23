bump: minor

### Removed
- The `/smoothslopes debug hold`, `release` and `status` test commands, and the
  test hold they controlled. They are now in a separate test mod that the build
  makes for QA and CI and that is never released. Terrain smoothing, its config
  and its timing are unchanged. The mod has no commands of its own.
