### Fixed
- **A login can be created even if nine others share its username prefix** (platform#202). The username is built from
  the name; admin-backend tried it and the variants 2 to 9, then the account failed with 500. It now tries up to 99.
  If none is free, the account is refused with 409 and a readable message instead of 500.
