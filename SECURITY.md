# Security Policy

## Reporting a vulnerability

**Do not open a public issue for security problems.** Report them privately through GitHub: the repository's **Security** tab → **Report a vulnerability** (GitHub private vulnerability reporting).

Please include:

- the affected version (shown at the top of the Settings tab)
- what an attacker can achieve (e.g. sign something the user did not see, make a wrong recipient look verified, read the seed)
- steps or a sample `sol-sign-request` / transaction to reproduce

In scope: anything that leads to signing a transaction the review screen misrepresents, seed or key disclosure, bypassing authentication, or breaking the offline guarantees. Out of scope: attacks that require the user's unlocked offline phone plus their PIN, or a compromised OS.

I will acknowledge reports as soon as I can, fix confirmed issues with a regression test, and credit reporters in the release notes unless they prefer otherwise.

## Supported versions

Only the latest release receives fixes.
