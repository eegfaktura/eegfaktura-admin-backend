### Added (contract with eegfaktura-admin)
- **`POST /eeg/passwordMail?tenant=<id>` with `{"username": "…"}` sends the mail to set the password again**
  (platform#325), for a person who did not use the link in time. It answers `{status, message}`: 200 when the mail was
  sent, 409 when the account does not belong to the EEG, is disabled or has its password set already, 500 when the
  mail could not be sent. Role `superuser`, like the other routes.

### Changed
- **The link in the mail to set the password is valid for 7 days** (platform#325), also for a new account; before, the
  Keycloak realm's default applied.
