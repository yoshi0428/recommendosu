# Security Policy

## Supported Versions

Only the currently deployed version of **recommendosu** (the web app at `recommendosu.com`, its API, and the official Discord bot) and the latest commit on the default branch are supported with security updates.

## Reporting a Vulnerability

**Please do not report security vulnerabilities through public GitHub issues.**

Instead, report them privately using **GitHub Private Vulnerability Reporting**:
1. Go to the [Security tab](https://github.com/yoshi0428/recommendosu/security) of this repository.
2. Click **Report a vulnerability**.

Please include:
- A clear description of the vulnerability and its potential impact.
- Step-by-step instructions or a proof of concept to reproduce it.
- Any relevant details (affected endpoint, browser/client, or Discord command).

## What to Expect

This is an independently maintained project. You can expect:
- **Initial acknowledgment:** within 3-5 days.
- **Status updates:** as the issue is investigated and patched.
- **Disclosure:** Once a fix is deployed, we can coordinate public disclosure if desired.

## Scope

**In scope:**
- `recommendosu.com` web application and backend API
- Authentication, osu! OAuth token/session handling, and user data privacy
- The official recommendosu Discord bot

**Out of scope:**
- Vulnerabilities in third-party services (osu! API, Discord, hosting/DNS providers)
- Denial-of-service (DoS/DDoS) or automated stress testing against the live deployment
- Social engineering or spam