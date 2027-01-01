### Added (contract with eegfaktura-admin)
- **`POST /eeg/passwordMail?tenant=<id>` with `{"username": "…"}` sends the mail to set the password again**
  (platform#325), for a person who did not use the link in time. It answers `{code, message}`: 200 when the mail was
  sent, 409 when the account does not belong to the EEG, is locked, has no e-mail address or does not have to set a
  password, 502 when Keycloak could not send the mail. Role `superuser`, like the other routes.
- **The accounts of EEG administrators can be managed without Keycloak** (platform#326), role `superuser`, answers as
  above:
  - `POST /eeg/account/remove?tenant=<id>` with `{"username"}` takes one EEG from the account; its other EEGs stay.
  - `POST /eeg/account/lock` with `{"username", "locked"}` locks the whole account and ends its sessions, also the
    consents for registered providers, or unlocks it.
  - `POST /eeg/account/update` with `{"username", "firstname", "lastname"}` and optionally `"email"`; the username stays, a new address
    counts as verified, one that another account has is refused (409).
  - `POST /eeg/accounts/search` with `{"text"}` finds accounts of all EEGs by name, e-mail or username (at least 3 characters)
    and answers `{accounts, more}` with at most 50 accounts.
- Accounts with the realm role `superuser` and technical accounts are protected: these changes are refused (409).
- `GET /eeg/accounts` also returns `tenants` (all EEGs of the account) and `protected`.
- The result of each account of `POST /eeg/account` and `POST /eeg/register` has `mailFailed`: the account exists, but
  the mail to set the password could not be sent. For an existing account that is locked, `message` says so.
- Each change to an account writes one log line (`event.action=account.*`) with the Keycloak ids of the acting person
  (`user.id`) and of the changed account (`user.target.id`), without name or e-mail.

### Fixed
- When creating or linking an account failed halfway, a second try was refused ("weniger Rechte") and the account had to be
  corrected in Keycloak. The groups are now set together with a new account, and an existing one gets the EEG last.
- An account without a password is no longer reported as linked when its first password could not be set.

### Changed
- **The link in the mail to set the password is valid for 3 days** (platform#325), also for a new account; before, the
  Keycloak realm's default applied.
