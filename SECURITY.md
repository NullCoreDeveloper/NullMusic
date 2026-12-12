# Security Policy

## Supported Versions

Security fixes and updates are provided for the latest release branch of NullMusic:

| Version | Supported |
| ------- | --------- |
| 1.5.x   | Yes       |
| < 1.5   | No        |

## Reporting a Vulnerability

If you discover a security vulnerability in NullMusic:

1. **Do NOT** publish exploit details in a public GitHub issue.
2. Open a **Private Security Advisory** on GitHub (`Security -> Advisories -> Report a vulnerability`) in `NullCoreDeveloper/NullMusic`.
3. Include steps to reproduce, potential impact, and any suggested fixes if available.

## Security Best Practices

### For Developers

- **Never commit sensitive files**: signing keystores, passwords, API keys, and tokens must never be committed to Git.
- **Use environment variables / CI secrets**: pass release signing credentials and optional API keys via environment variables or GitHub Actions Secrets.

### For Users

- **Download from official releases**: install APKs only from `https://github.com/NullCoreDeveloper/NullMusic/releases` or the built-in app updater.
- **Protect personal tokens**: keep optional API keys (AI providers, `musixmatchUserToken`, Discord/Spotify/YouTube cookies) private.

## Sensitive Files (Must Stay Out of Git)

- `local.properties` — local Android SDK path
- `*.keystore` / `*.jks` — app signing keys
- `gradle.properties` overrides containing local secrets
- `secrets.properties` — API keys and secrets

## Data Privacy

NullMusic has no Firebase/telemetry backend: user library data, history, and optional tokens are stored locally on the device.
