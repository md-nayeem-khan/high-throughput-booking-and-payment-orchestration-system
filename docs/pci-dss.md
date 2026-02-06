# PCI-DSS compliance and security audit

How the platform keeps card data out of its systems, what it does for each PCI-DSS v4.0 requirement,
how it is tested, and what is left for the organisation: the external penetration test, the
assessments and the certifications cannot be done in code.

## 1. Scope: no card data

The platform never receives, processes or stores a card number (PAN), expiry date or security code.

```
browser / app ──card number──▶ payment provider's fields or SDK (their domain, their PCI scope)
      │                                │
      │◀────── one-time token ─────────┘
      ▼
API gateway ─▶ Booking ─▶ Orchestration ─▶ Payment Service ──token──▶ payment provider
                                                  ◀── reference, outcome, card brand + last 4
```

- The client tokenizes the card with the provider's hosted fields or SDK, so the card number goes
  from the user's device straight to the provider. `AuthorizePaymentRequest.paymentToken` is that
  one-time token; nothing in the API accepts card numbers.
- The provider's answer is reduced to a list of allowed fields before it is stored
  (`STORABLE_FIELDS` in `PaymentService`): status, reference, amount, currency, decline reason and
  code. Anything else it sends is dropped.
- For display, the payment keeps the card **brand and last four digits** only (columns
  `card_brand` and `card_last4`; the database refuses anything but four digits). PCI-DSS 3.4.1
  allows showing at most the first six and last four; the platform keeps less.
- The token is encrypted in the Orchestration Service's saga payload (AES-256-GCM, see
  [security.md](security.md#encryption-at-rest)) and never logged.
- Log masking replaces anything that looks like a card number (13 to 19 digits passing the Luhn
  check) with its last four digits, in every log line and JSON field, as a safety net.

With hosted fields the merchant's assessment is typically **SAQ A** (the provider serves the payment
page entirely) or **SAQ A-EP** (the platform's page loads the provider's script). Which one applies
depends on how the front end embeds the provider, and is for the QSA to confirm (section 5).

## 2. Webhooks from the provider

The provider calls `POST /api/v1/payment-webhooks` at the gateway, which forwards it to the Payment
Service's `POST /api/v1/payments/webhooks/gateway`. It carries no token (providers do not log in), so:

- **Signature**: header `Gateway-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256 of "<t>.<raw body>">`
  with the webhook secret (`payment-gateway-webhook-secret`, or Vault). Compared in constant time
  over the exact bytes received. Missing, malformed or wrong: `401`.
- **Replay**: a timestamp more than 5 minutes from the service's clock is refused.
- **Rate limit**: a bucket of its own at the gateway, so a webhook storm and user traffic cannot
  starve each other.
- **Trust**: a verified webhook is still not believed on its own: the outcome of a payment is always
  settled by asking the provider (`status`), so a forged or replayed event cannot change a payment.

The deployment smoke tests check that a forged webhook is refused through the public address and at
the Payment Service itself.

## 3. Measures by requirement (PCI-DSS v4.0)

| Requirement | What the platform does | Where |
|---|---|---|
| 1. Network security controls | Default-deny NetworkPolicies; each service admits only its callers, each data store only its users; egress limited to DNS, the namespace, Vault and HTTPS. Istio `AuthorizationPolicy` per service on mTLS identities | Helm chart, [security.md](security.md#encryption-in-transit) |
| 2. Secure configurations | Non-root, read-only root filesystem, no capabilities, seccomp; no default passwords (generated or from Vault); service accounts without API tokens unless they log in to Vault | Helm chart |
| 3. Protect stored account data | No PAN, no sensitive authentication data. Brand and last 4 only. Tokens and personal data encrypted per field (AES-256-GCM), volumes encrypted (KMS) | Section 1, [security.md](security.md#encryption-at-rest) |
| 4. Strong cryptography in transit | TLS 1.3 at the edge, HSTS; mTLS between services; `sslmode=verify-full` to PostgreSQL | [security.md](security.md#encryption-in-transit) |
| 5. Malware protection | Distroless-style images without shells or package managers; images rebuilt on every change and scanned (Trivy) | Dockerfiles, `security.yml` |
| 6. Secure systems and software | Code review on pull requests; SpotBugs with FindSecBugs, SonarQube, dependency and image CVE scans, OWASP ZAP baseline and API scans; parameterised queries only (Spring Data, JdbcTemplate with bind parameters; no SQL built from input); output is JSON with `nosniff` and a `default-src 'none'` CSP | CI (`ci-cd.yml`, `security.yml`) |
| 7. Access by need to know | Roles USER, PARTNER, SUPPORT, ADMIN checked at the gateway and again in each service; users see only their own bookings | [security.md](security.md#roles-rbac) |
| 8. Identify and authenticate | OIDC (Keycloak): 15-minute access tokens, rotating refresh tokens, brute-force lockout, password policy; MFA to be required for SUPPORT and ADMIN in the realm (organisational setting, section 5) | [security.md](security.md#identity-oauth2--openid-connect) |
| 9. Physical access | The cloud provider's (its PCI Attestation of Compliance covers it) | Section 5 |
| 10. Log and monitor | JSON logs with request ids to the log store; card data and personal data masked; Vault audit log of every secret read; metrics and alerts | [observability.md](observability.md), [security.md](security.md#secrets-hashicorp-vault) |
| 11. Test security regularly | Automated scans on every change and weekly; external penetration test yearly and after significant changes; quarterly ASV scans of the public address | Section 4 |
| 12. Policies and programmes | Organisational | Section 5 |

## 4. Security testing

### Automated, in CI

| What | When | Fails on |
|---|---|---|
| SpotBugs with FindSecBugs (injection, weak crypto, ReDoS, log injection, ...) | every pull request | any finding not excluded with a reason in `config/spotbugs/exclude.xml` |
| Trivy: library CVEs and committed secrets | every pull request, weekly | HIGH or CRITICAL with a fix, unless in `.trivyignore` with a reason |
| Trivy: the six images (base packages and jars) | every pull request, weekly | the same |
| OWASP ZAP baseline scan of the gateway | main, weekly, by hand | rules in `.zap/rules.tsv` |
| OWASP ZAP API scans of the Booking, Inventory and Payment APIs (active: SQL injection, XSS, path traversal, command injection, SSRF, ...) with a valid token | main, weekly, by hand | rules in `.zap/rules.tsv` |
| Integration tests of authorization: every role against every endpoint, other users' bookings, forged and expired tokens, forged webhooks | every pull request | any failure |

Findings fixed while setting these up: a ReDoS-prone email pattern in log masking, a public map
exposed by the encryption settings, the webhook route forwarding to a path the Payment Service did
not serve (webhooks were lost), missing response headers at the gateway (CSP, Referrer-Policy,
Permissions-Policy, HSTS), and 84 HIGH or CRITICAL CVEs in the libraries. Those with a fix in their
current release line were upgraded in `pom.xml` (Tomcat, Netty, Jackson, the PostgreSQL driver,
Snappy, lz4, BouncyCastle, HttpClient, Guava). The 18 left are in Spring Framework, Security, Boot,
Cloud, Kafka clients and Micrometer, fixed only in newer release lines: they are listed in
`.trivyignore` with an expiry, and need the Spring Boot upgrade below.

### Penetration test by an outside firm

Automated scans find known patterns; a tester finds the flaws in how the pieces fit together. Hire
a CREST- or OSCP-certified firm independent of the developers (PCI-DSS 11.4.1), at least yearly and
after every significant change (a new payment flow, a new public endpoint, a change of identity
provider).

**Scope**: the public address (gateway, sign-in), the APIs behind it with a token of each role, the
webhook endpoint, and from inside the cluster: segmentation (a compromised pod of one service must
not reach another's database or internal API: 11.4.5), the mesh policies and Vault access.

**Test cases the report must cover**, and what the platform should do:

| Class | Tests | Expected |
|---|---|---|
| SQL injection | Every query, path and body parameter, sort and filter fields, headers stored by the services | `400` validation errors; never a database error, delay or different data |
| XSS | Stored values that come back (user and item ids, notification text) and reflected parameters | JSON only, `Content-Type: application/json`, `nosniff`, `default-src 'none'` CSP; no HTML anywhere |
| CSRF | State-changing calls from another origin with the user's browser | Impossible: tokens are bearer headers, never cookies; CORS allows only configured origins |
| Authentication bypass | No token, expired, forged signature, `alg: none`, another issuer or audience, a token without `sub`, a replayed refresh token | `401` every time; refresh-token reuse ends the session |
| Authorization (IDOR, privilege escalation) | Another user's booking id, a PARTNER acting for a user it did not book for, a USER on admin or refund endpoints, internal APIs through the gateway | `404` for others' bookings, `403` for roles, `404` for unrouted internal paths |
| Sensitive data exposure | Error bodies, stack traces, headers, logs, saga and notification tables, Kafka topics, backups | No card data anywhere; tokens and personal data encrypted at rest; masked in logs; no stack traces in responses |
| Webhooks | Forged, replayed, altered body, old timestamp | `401` |
| Rate limiting and abuse | Sign-in brute force, booking floods, idempotency-key reuse | `429`; brute-force lockout; same result for a repeated key |

**Runbook**

1. Agree scope, dates and rules of engagement in writing; name a contact on each side.
2. Give the testers a staging environment with production's configuration and synthetic data,
   accounts of each role, the partner client, and the API contract. Never production card data.
3. Tell the on-call team, so alerts during the test are not treated as an attack (but are still
   checked: they show whether detection works).
4. Receive the report. Rate every finding (CVSS), open an issue for each, fix critical and high
   before the next release, medium within 90 days.
5. Have the firm retest the fixes (11.4.4) and keep the report and retest for the assessor.

## 5. For the organisation

These cannot be done in the repository; the platform is built to pass them.

- [ ] **Platform upgrade** (engineering, before the `.trivyignore` entries expire on 2027-03-31):
      Spring Boot 3.2 and Spring Cloud 2023.0 are past their open-source support (PCI-DSS 6.3.3:
      security patches within a month for critical ones). Move to Spring Boot 4 and Spring Cloud
      2025 (Spring Framework 7, Jakarta EE 11, Jackson 3, Kafka clients 4), or buy commercial
      support for the 3.2 line meanwhile.

- [ ] **Penetration test**: contract the firm and run section 4 before go-live, then yearly.
- [ ] **ASV scans**: quarterly external vulnerability scans of the public address by a PCI Approved
      Scanning Vendor, and after significant changes (11.3.2).
- [ ] **PCI-DSS validation**: with the acquirer, determine the merchant level; complete the SAQ (A or
      A-EP, section 1) or, at level 1, a Report on Compliance by a QSA. Collect the payment provider's
      and the cloud provider's Attestations of Compliance.
- [ ] **SOC 2 Type II**: choose the trust services criteria (security, availability, confidentiality),
      run a readiness assessment, then an audit period of 6 to 12 months with a CPA firm. Evidence
      already produced here: CI history, code reviews, access controls, change management through the
      pipeline with approvals, monitoring and the Vault audit log.
- [ ] **ISO/IEC 27001**: establish the information security management system (scope, risk
      assessment, Statement of Applicability against Annex A), internal audit and management review,
      then the stage 1 and stage 2 certification audits by an accredited body.
- [ ] **Policies**: information security, access control (joiners, movers, leavers; quarterly access
      reviews), incident response with a tested plan, key management, vendor management, data
      retention. Security awareness training for everyone, secure coding training for developers.
- [ ] **Identity provider settings**: require MFA for SUPPORT and ADMIN users in the production realm;
      review who holds those roles quarterly.
- [ ] **Log retention**: keep security logs for at least a year, three months immediately available
      (10.5.1); ship the Vault audit log to the same store.
