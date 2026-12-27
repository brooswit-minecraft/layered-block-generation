bump: patch

### Fixed
- Prioritize Layered Block Generation in 16×16×16 sections nearest any player, including vertical distance. Nearby terrain finishes before distant terrain rather than spreading partial work across the entire chunk queue. Cave scans use a small local halo and match nearby surfaces by depth; existing write budgets and nonblocking neighbor checks remain in place.
