# Kobol Security Guide

## Boundaries

Kobol owns language syntax, type rules, safe defaults, and neutral contracts.
Capability adapters own provider setup, key stores, and protocol-specific
integration.

Core must not expose provider keys, byte encodings, salts, nonces, KDF
parameters, ML-KEM internals, or X.509 types in normal Kobol code.

## Choose the operation

| Need | Use |
|---|---|
| Compare content or create a fingerprint | SHA-256 hash |
| Match a legacy MD5 value | MD5 compatibility helper |
| Encrypt password-derived legacy text | `KobolSecurity` |
| Encrypt new application data | `kobol-crypto` named key |
| Protect with a managed AES-256 key | `CLASSICAL` + `REQUIRE-CLASSICAL` |
| Protect text, bytes, streams, or files with PQC hybrid | `HYBRID-PQC` + `REQUIRE-HYBRID` |
| Require ML-KEM without a classical component | `PQC-ONLY` + `REQUIRE-PQC` |
| Sign or verify a document | `SIGN DOCUMENT` / `VERIFY DOCUMENT` |
| Require hybrid transport | TLS adapter implementing `TlsCapability` |
| Require compliance profile | Provider adapter passing `CryptoProfileGuard` |
| Protect network transport | TLS stack through a capability adapter |
| Sign or verify artifacts | Dedicated signing adapter; not `ENCRYPT` |

## Hashing

A hash is one-way. It is not encryption. A hash cannot provide secrecy or
decrypt back to the original value.

Use SHA-256 for new fingerprints.

```kobol
CALL kobol.text.hash USING value, "SHA-256" GIVING fingerprint
```

MD5 remains available for legacy compatibility only:

```kobol
CALL kobol.security.md5 USING legacy-value GIVING legacy-checksum
```

Do not use MD5 for passwords, security integrity, signatures, tokens, tamper
detection, or download verification. MD5 collisions make it unsuitable for
trust decisions.

## Encryption

Use `ENCRYPT` and `DECRYPT` for reversible protection.

```kobol
RETURN ENCRYPT value USING KEY "customer-key" MECHANISM HYBRID-PQC POLICY REQUIRE-HYBRID PURPOSE "customer:name"
RETURN DECRYPT envelope USING KEY "customer-key" MECHANISM HYBRID-PQC POLICY REQUIRE-HYBRID PURPOSE "customer:name"
```

The mechanism and policy are typed language tokens. Normal Kobol code does not
select X25519, ML-KEM-768, AES-GCM, PBKDF2, salts, or nonces.

## Scope ownership

Kobol owns:

1. `ENCRYPT` / `DECRYPT` syntax and type rules.
2. `TEXT`, `BYTES`, and file lowering.
3. Mechanism and policy compatibility checks.
4. Failure codes, diagnostics, and examples.
5. Provider-neutral capability contracts.

Capabilities own:

1. Bouncy Castle or other provider code.
2. Key-store, vault, HSM, and cloud KMS adapters.
3. TLS implementation and peer interoperability.
4. Signature formats and certificate processing.
5. FIPS-validated deployment profiles.

Hybrid TLS, signatures, and FIPS certification remain outside compiler core.
Kobol may expose neutral policy after a capability proves those adapters.

## Secret handling

Log key names only after confirming they contain no sensitive data. Never log
key material, plaintext, ciphertext, passwords, nonces, or raw failure data.
Use a managed key store in production. The in-memory store is for tests.

## Migration rule

Retain legacy operations only when a compatibility need exists. New output must
use an authenticated format. Legacy APIs should guide users toward the safe
replacement in KDoc, Kobol docs, and IDE hover.
