# Admission replay protection

How the deflector keeps one solved challenge from yielding more than one admission:
[`SignedAdmissionTokenGenerator`](../../src/main/java/org/sensepitch/edge/SignedAdmissionTokenGenerator.java)
(the `v1` scheme), the scheme interface
[`AdmissionTokenGenerator`](../../src/main/java/org/sensepitch/edge/AdmissionTokenGenerator.java),
the `legacy` scheme
[`DefaultAdmissionTokenGenerator`](../../src/main/java/org/sensepitch/edge/DefaultAdmissionTokenGenerator.java)
and the answer path in [`Deflector`](../../src/main/java/org/sensepitch/edge/Deflector.java). The
wire format is in the class doc of `SignedAdmissionTokenGenerator`, the flow in
[Proof-of-work admission](pow-admission.md). This document records why the scheme is built this
way and what was compared.

## Purpose and scope

The deflector gives a browser an admission cookie after a correct proof-of-work answer. The
admission is a bearer cookie: it raises the cost of clients that do not keep a cookie, it does not
identify a person. The edge is no access-control or rate-limiting gateway, so the design must stay
cheap on the request path and needs no shared state between replicas.

The `legacy` scheme has two gaps. Its challenge is the issue time in base 23, unsigned, so a
client can make one up, also up to five minutes in the future. And every correct answer gets a new
random token, so one solve, submitted again and again within the five minutes, yields any number
of admissions, each valid for five days.

The attacker is remote and unauthenticated: it can fetch pages, solve a challenge once or many in
parallel, copy challenges, answers and cookies between clients, and repeat requests. It cannot
read the secrets or break SHA-256 or HMAC-SHA256. The goal: one solved challenge yields one
admission, on every replica. As long as an admission is an unlimited bearer cookie, many
admissions from one solve are worth no more than one admission copied to many clients; the goal
pays off fully together with per-token accounting, the abnormal-use entry in `NOT-YET.md`.

Out of scope: abnormal-use detection, CAPTCHA, fingerprinting or reputation services, a
compromised secret, browser or TLS endpoint, and authorization after admission.

Requirements of the `v1` challenge and token, set by the maintainer on 2026-12-01; the format in
"Tag over the text, base 62 challenge, base32 token" follows from them:

1. Alphanumeric only, like the legacy token (doc of `DefaultAdmissionTokenGenerator.
   ENCODING_RADIX`): selectable by double click, no escaping in cookies, headers, URLs and logs.
2. The token is checked on every request: one HMAC and encoding or decoding by bit shifts or a
   `long` loop, no `BigInteger`. The challenge, made once per page and checked once per answer,
   may use a denser, slower encoding.
3. Exactly one accepted text: any changed character fails verification.
4. A tag of at least 128 bits, RFC 4868 section 2.3 ("exactly half the algorithm output size",
   the birthday bound) and RFC 2104 section 5 (half the hash, at least 80 bits), both read
   2026-11-30: HMAC-SHA256 truncated to 16 bytes.
5. The id keeps two challenges of one generator apart that are issued in the same millisecond:
   48 random bits. Expected collisions per generator, all nodes together (pairs in one
   millisecond divided by 2^48, arithmetic): about one in 180 years at 10,000 challenges per
   second, about one per week at a million per second. A collision gives two visitors who both
   solved a challenge the same admission, so their requests merge in the logs; nobody is admitted
   without work. A higher rate is the reason to widen the id. The id need not be secret or
   unpredictable: the tag makes a challenge authentic, and a predicted challenge still costs the
   full proof of work within its window.
6. The issue time in milliseconds: with the answer, the server can derive the whole round trip
   from the page to the answer from the signed time. At least 30 years of range.
7. A fixed length, and the challenge ends with its tag: the proof of work hashes
   `challenge + nonce` without a delimiter, so no character may move between them unnoticed,
   the challenge splicing of ALTCHA, CVE-2025-68113, explained in "Implementations
   investigated".
8. Short: the token is in every cookie, `Sp-Admission-Token` header and request log line.

## Overview

A generator in `tokenGenerators` has a prefix, a secret and a scheme, `legacy` by default. The
first generator issues the challenge of the page. An answer is verified by the generator its
challenge names: a `v1` challenge by its first character, any other by the first generator. That
generator checks issue time and tag, the deflector checks the proof against the site's target, and
the generator issues the admission.

| | `legacy` | `v1` |
| --- | --- | --- |
| Challenge | issue time, base 23, unsigned | prefix, time, random id, HMAC tag |
| Accepted | 5 minutes before and after | 5 minutes after, 30 seconds before issue |
| Admission | random, 4-byte checksum | the challenge with a 16-byte HMAC tag of its own |
| Same answer again | a new admission | the identical admission |

Rollout, a key rotation:

1. Install the release on every node; nothing changes while the first generator is `legacy`.
2. Add a generator with a new prefix and `scheme: v1` behind the old one on every node, so every
   node verifies its challenges and tokens.
3. Move it to the front; the nodes now issue signed challenges and derived admissions.
4. Remove the old generator once its admissions have expired, after `admissionMaxAgeMillis`;
   that also ends its `admission0` histories.

Rollback moves the old generator back to the front.

## Design decisions

### The admission is derived from the challenge, no state

Decided 2026-11-24. The token of a `v1` challenge is the challenge without its tag, with a tag of
the token key. Any node with the generator computes the same token for the same challenge, whatever the nonce, the answer time or the node's address. One
solve yields one admission everywhere, with no shared store, no memory per challenge and no new
failure mode on the answer path. This is why `AdmissionTokenGenerator` issues and verifies the
challenge too: only the generator that made the challenge can derive the admission from it.

### A replay succeeds idempotently

Decided 2026-11-27. A replayed answer gets 200 and the same token. A browser that retries after a
lost response keeps working; rejecting the replay needs state, see "Alternatives considered".
Consequence: replays are not visible in the metrics.

### The scheme belongs to the prefix and is switched on by configuration

Decided 2026-12-01. The prefix selects the generator, and the generator knows its scheme, so
neither challenge nor token carries a version marker, and the rollout is the existing key
rotation instead of an order of releases. A `v1` token presented under a `legacy` prefix is not
accepted. Sites that accept each other's admissions share the generator configuration anyway.

### Challenge and token carry no difficulty or site

Decided 2026-12-01. The receiving site checks the proof against its own `hashTargetPrefix`. A
challenge issued by an easier site fails the proof on a harder one and is solved again, so a
solve on a cheap site cannot admit to an expensive one, without signing the difficulty. The
admission is not bound to the site either (decided 2026-11-24): it is valid on every site that
shares the generator, and separate secrets separate sites.

### Five minutes and 30 seconds

Decided 2026-11-27. A `v1` challenge is accepted five minutes after its signed issue time and at
most 30 seconds before it, so a client can no longer stretch a value to ten minutes. The clock is
the deflector's, the one of the admission checks. A generator must stay configured five and a
half minutes after it stopped issuing, or open pages fail once.

### The challenge travels in a cookie, the page is static per host

Decided 2026-12-01. The `sensepitch-ch` cookie carries the challenge to the script, readable (not
HttpOnly) and for 300 seconds, the challenge lifetime; the page carries none, so it depends only
on the site and the host and is rendered once per site, with the host line substituted per
request. The script already needs cookies for the admission; a missing challenge cookie also
catches a browser that blocks cookies without saying so in `navigator.cookieEnabled`. The answer
still sends the challenge as a parameter, and the server verifies that value, so two tabs each
answer the challenge they read even when the second page replaced the cookie. The window comes
from the signed time, not from `Max-Age`: RFC 6265 section 4.1.2.2 (read 2026-11-30) lets a
user agent drop a cookie earlier and section 8.3 lets a client alter it.

### Hard cut at the switch

Decided 2026-11-27. An unsigned challenge is verified only by a first generator of the `legacy`
scheme. From the moment the `v1` generator is first, a page loaded before gets 400 for its answer
and the browser solves the new page once; accepting unsigned challenges longer would keep the
replay hole open. Admissions of the `legacy` scheme stay valid until they expire.

### Tag over the text, base 62 challenge, base32 token

Decided by the maintainer on 2026-12-01, from the requirements in "Purpose and scope"; the layout
is in the class doc of `SignedAdmissionTokenGenerator`:

- The tag is HMAC-SHA256 over the encoded text and compared as text. Any other spelling changes
  the text, so requirement 3 needs no canonical encoding and no alphabet check, and the encoding
  is free to follow requirements 1 and 2.
- The challenge is base 62: prefix, time (8 characters), id (9 characters, 6 random bytes), tag
  (22 characters), 40 characters. Its tag needs a `BigInteger` division, once per page and
  answer.
- The token is the challenge without its tag, plus a tag of the token key in base32hex lowercase
  (RFC 4648 section 7), 26 characters, 44 in total. Per request that is one HMAC, a base32
  encoding by bit shifts and a time decode of eight base 62 digits in a `long`. The token names
  its challenge, which helps reading the log; it reveals nothing, the challenge was in the
  visitor's cookie.
- Time in Unix epoch milliseconds, 8 base 62 digits, about 6,900 years: no epoch of our own. Six
  digits of seconds would last 1,800 years but lose the round trip of requirement 6.
- The keys are derived from the secret with distinct labels, so a challenge is no token and
  neither is a history signature.
- The browser hashes the challenge as an opaque string, so `script.js` needs no change; a vector
  in `src/test/javascript/challenge.test.cjs` checks it.

The tag uses [`PrecomputedHmacSha256`](../../src/main/java/org/sensepitch/edge/PrecomputedHmacSha256.java):
the key pads are hashed once per key (RFC 2104 section 4), so a tag takes two SHA-256
compressions, the message and the inner digest, instead of four, with no `Mac.getInstance` or
`init` per call; the output is the standard HMAC. A smaller token would not help: a SHA-256 block
is 64 bytes, and the signed text of 18 bytes fits one compression. The token's tag is compared
digit by digit, without building a string.

Measured 2026-12-01 on an AMD Ryzen AI 7 PRO 360 (SHA extensions), JDK 25.0.5, a loop of 2
million calls per round after warm-up, not JMH, ns per call:

| | ns |
| --- | --- |
| `v1` token check, with `Digests.hmacSha256` and string compare | 420 |
| `v1` token check, precomputed pads, compare in place | 170 |
| legacy token check (one compression, 4-byte checksum) | 120 |
| HMAC-SHA256 with `Digests.hmacSha256` | 315 |
| HMAC-SHA256 with a reused `Mac` | 155 |
| HMAC-SHA256 with precomputed pads | 115 |
| one SHA-256 of 18 bytes | 90 |

The vectors are in `SignedAdmissionTokenGeneratorTest`, computed with Python's `hmac`,
`hashlib`, `base64` (base32hex) and a base 62 encoder of its own, independently of the code.

### The history cookie is the same for both schemes

The `admission0` cookie keeps its framing, signed with the history key of the generator its
original token names. Count and tag are read from the right, since the tokens of the two schemes
differ in length. A history started by a `legacy` token continues through `v1` admissions and back.

## Implementations investigated

Proof-of-work and challenge products were read on 2026-11-24; the local replay-prevention
libraries on 2026-11-20. "Read" below means the source code; "docs" means the vendor's
documentation only, so the statement is the vendor's claim, not verified in code.

| Project | Challenge | Replay of a solution | Admission after the solve |
| --- | --- | --- | --- |
| Anubis | random, stored at issue | rejected, `Spent` flag in a store | signed JWT, bearer, optional IP binding |
| ALTCHA | HMAC-signed salt with expiry | rejected by a registry the integrator keeps | up to the integrator |
| Friendly Captcha | per visitor, vendor service | rejected centrally, `response_duplicate` | up to the integrator |
| Cloudflare Turnstile | vendor service | rejected network-wide, eventually consistent | up to the integrator |
| mCaptcha | short-lived config, cached | rejected, nonce cache (Redis backend) | up to the integrator |
| go-away | derived from client data, no state | same result again, idempotent | bound to the client data |
| haproxy-protection | optional IP binding | not investigated | cookie with a server-side time bucket |

All products except go-away reject a second use with server-side state; go-away is the only
stateless and deterministic design, the shape of Option A. None limits how often an admission
cookie may be used: where the product issues one, it is a bearer credential with an expiry and
optional client binding. This supports "Unlimited use until expiry".

### Anubis

[TecharoHQ/anubis](https://github.com/TecharoHQ/anubis), `lib/anubis.go` at `main` `7903b22`
(2026-11-23), read. `issueChallenge` creates a UUIDv7 identifier and 64 random bytes and stores
the challenge with a 30-minute TTL when the page is served. `PassChallenge` takes one of 256
process-local mutexes selected by the identifier hash, loads the challenge, rejects it as
`double_spend` when `Spent` is set, validates the proof of work and the policy rule, the method,
the difficulty and the extensions recorded at issue, then stores it with `Spent = true` and signs
a JWT with the challenge identifier, method and policy rule hash. The JWT is verified by
signature and expiry only; `--jwt-restriction-header` optionally binds it to the hash of one
request header, e.g. the client IP.

The store is pluggable (`lib/store`: memory, bbolt, valkey, s3api). The valkey store's `Set` is a
plain `SET` with expiry, without `NX`, and the lock is per process, so with several replicas
sharing valkey the check and the write are not atomic across replicas. This is inferred from the
code, not tested. Conclusions used here: strict rejection needs state; storing at issue makes
the store grow with page fetches; a shared store needs an atomic consume operation.

### ALTCHA

[Security recommendations](https://altcha.org/docs/integration/security-recommendations/), docs.
The challenge is a random salt with an optional `expires` parameter, signed with HMAC by the
server. The docs require the server to make each challenge single-use by keeping a registry of
solved challenges for at least the expiry time (20 minutes to one hour recommended); the hosted
Sentinel product has this built in.

Challenge splicing, [CVE-2025-68113](https://osv.dev/vulnerability/CVE-2025-68113), advisory
[GHSA-6gvq-jcmp-8959](https://github.com/altcha-org/altcha-lib/security/advisories/GHSA-6gvq-jcmp-8959),
published 2025-12-14, read 2026-12-01. The advisory states that "The HMAC signature does not
unambiguously bind challenge parameters to the nonce", so an attacker can "reinterpret a valid
proof-of-work submission with a modified expiration value" and reuse a solved challenge beyond
its lifetime. ALTCHA's proof of work hashes `salt + number`, and the parameters such as
`expires` are part of the salt (`salt + '?' + params`, read in the JS library's
`lib/index.ts`). Fixed in altcha-lib (npm) 1.4.1, the Java library 1.3.0 and the Go, Python,
Ruby and Erlang libraries 1.0.0; the advisory's workaround is a delimiter at the end of the salt,
e.g. `<salt>?expires=<time>&`.

How the splice works, an illustration of ours, not from the advisory, which gives no example and
does not show the HMAC input: the hash sees only the concatenation, not where the salt ends and
the number begins.

```text
issued:  salt "?expires=1700000000"   number "42"   hashed "?expires=170000000042"
spliced: salt "?expires=17000000004"  number "2"    hashed "?expires=170000000042"
```

The hash is the same, so the proof of work still holds, but the server now reads
`expires=17000000004`, ten times later. If the signature does not fix the boundary either, the
spliced submission verifies. With the delimiter, the hashed text is
`?expires=1700000000&42`; moving the `4` also moves the `&`, which changes the hashed text.

This project hashes `challenge + nonce` without a delimiter too. A `v1` challenge avoids the
splice without one, see "Tag over the text, base 62 challenge, base32 token": it has a fixed
length, so the server takes exactly 40 characters as the challenge and nothing of the nonce, and
its tag covers all of them, the time included, so a challenge with characters taken from or given
to the nonce no longer verifies. It ends with its tag, so the boundary to the nonce lies next to
the tag. The `legacy` challenge is not signed at all; a client can make up its time directly.

### Friendly Captcha

[Verify the response](https://developer.friendlycaptcha.com/docs/v2/getting-started/verify),
docs. Replay is rejected by the vendor's central verification service, which reports
`response_duplicate` (v2) or `timeout-or-duplicate` (v1). The docs advise treating a failed
verification leniently, since it can have benign causes. Not comparable in topology, because the
state lives in one vendor service.

### Cloudflare Turnstile

[Server-side validation](https://developers.cloudflare.com/turnstile/get-started/server-side-validation/),
docs. A token is valid for 300 seconds and for one validation; a repeat fails with
`timeout-or-duplicate`. The redemption state spreads through Cloudflare's network with a delay:
the stated objective is to reject at least 99% of repeats made five or more seconds after the
first success. An `idempotency_key` sent with the first validation lets the integrator retry the
same validation safely. This is the model of "A propagated set" and shows that a large operator accepts a
short, bounded window instead of strict global single use.

### mCaptcha

[mCaptcha README](https://github.com/mCaptcha/mcaptcha) and
[libmcaptcha 0.2.4 `cache`](https://docs.rs/crate/libmcaptcha/latest/source/src/cache/mod.rs),
docs and module documentation. A proof-of-work configuration lives 30 seconds and can be used
once; the cache keeps proof-of-work details and nonces to prevent replay and has a Redis backend.
The Redis key scheme was not read.

### go-away

[go-away](https://git.gammaspectra.live/git/go-away), `lib/challenge/key.go` on `master`, read.
The challenge key is SHA-256 over a label, the challenge name, the client's network prefix,
selected request headers, an expiry time bucket and the private key fingerprint, separated by
NUL bytes. No state is kept; the same client in the same bucket gets the same key, so a replay
from the same network yields the same result, and one from another network prefix fails. It
shows two things: a stateless, deterministic design is used in practice, and binding
to a network prefix instead of an exact address is a middle ground, see "Alternatives
considered". How the cookie is verified against the key was not traced.

### haproxy-protection

[fatchan/haproxy-protection](https://github.com/fatchan/haproxy-protection) and the
[original README](https://git.cavemanon.xyz/Cavemanon/haproxy-protection/src/commit/c03a16214bed12af1d3c343a5a771c032d0a7ed8/README.MD),
README only. `CHALLENGE_INCLUDES_IP` locks a solved challenge to the IP address or Tor circuit;
cookie expiry is a server-side time bucket inside the cookie hash rather than a client-side
expiry. Replay handling of a solution was not investigated.

### Replay prevention libraries

Read locally on 2026-11-20, not proof of work, but the same two mechanisms. Passlib 1.9.3
(`python3-passlib` 1.9.3-1ubuntu1): the TOTP tutorial section "Preventing Token Reuse" and
`TOTP.match` (`passlib/totp.py`, lines 1126-1218) reject a counter equal to the last one used and
keep it for `period + window` seconds, i.e. for the verification window, not the credential
lifetime. OAuthlib 3.3.1 (`python3-oauthlib` 3.3.1-1build1):
`validate_timestamp_and_nonce` (`oauthlib/oauth1/rfc5849/request_validator.py`, lines 571-620)
requires a stored nonce/timestamp record to reject a repeat; `generate_nonce`
(`oauthlib/common.py`) combines a timestamp with a random number.

### This project

The code linked in the introduction and [Proof-of-work admission](pow-admission.md) were read. The existing
`doc/kubernetes-support/3-gap-analysis.md` states that the challenge is not signed and that
signing is a separate hardening item; the `v1` scheme is that item.

### Not read

Hashcash keeps a database of spent stamps until they expire, and Privacy Pass (RFC 9576-9578)
leaves double-spend prevention of redeemed tokens to the origin. Both are recalled, not read for
this document. RFC 6238 (TOTP), RFC 5849 (OAuth 1) and RFC 8555 (ACME nonces) were not read either.

## Alternatives considered

- **A consumed-challenge set per node.** Rejects a second answer, so replays become visible and
  countable. It costs memory per accepted answer for the challenge window (about 14 MB at an
  assumed 1,000 answers per second and 48 bytes per entry, arithmetic, not measured), needs a cap
  that becomes a denial path, breaks browsers that retry after a lost response, is forgotten on
  restart, and with `N` replicas still accepts up to `N` answers. Only worth it if replay
  visibility becomes a requirement; combined with the derived admission, all `N` get the same
  token.
- **A shared store**, e.g. one `SET NX PX` in Redis per answer. The only strict single use across
  replicas and restarts, but a new dependency, credentials and an outage mode that blocks new
  admissions in an edge that has no shared request state. The consume must be atomic; Anubis's
  process-local lock with a plain `SET` is not, see above. Deferred.
- **A propagated set**, the Turnstile model: each node broadcasts consumed ids to its peers.
  Rejection after a short delay without a store, but the edge has no peer messaging, and the
  guarantee is probabilistic. Not pursued.
- **A request budget per admission.** Needs state per token for five days, on every request; a
  signed cookie cannot carry a counter the client cannot reset. None of the investigated products
  limits cookie use. Rejected.
- **A version marker in challenge and token** (`v1.`, `c1.`), with the scheme told by the shape.
  Implemented on 2026-11-30 as a reader, replaced the next day: the rollout would follow the order
  of releases instead of the configuration, and the prefix already names the generator.
- **The tag over the decoded bytes, base64url with one canonical spelling** (time 6, id 18, tag
  18 bytes, 57 characters). Implemented on 2026-11-30, replaced on 2026-12-01: the widths only
  served the base64 groups, and `-` and `_` break requirement 1.
- **A token id derived with HMAC from the challenge.** Needs a third key and hides nothing, since
  the visitor has the challenge; the challenge's own id serves.
- **The token in base 62 too.** Its tag would need a `BigInteger` division on every request,
  against requirement 2.
- **`SHA-256(key ‖ message)` instead of HMAC.** One compression instead of four, and safe for
  fixed-length messages with a truncated output, but a construction of our own instead of a
  standard one that every language can reproduce for vectors. The JDK has no cheaper standard
  MAC with a fixed key: Poly1305 needs one-time keys, SunJCE has no AES-CMAC, GMAC exists only
  through the GCM cipher, SipHash and BLAKE need a library.
- **The target in the signed challenge**, with the rule that a site accepts an equal or stronger
  target. Lets a solve on one site admit to another with a different difficulty, at the cost of a
  comparison rule and longer challenges. Checking the receiving site's own target is simpler and
  fails closed.
- **Keep the time challenge and shorten the window.** Narrows replay but does not stop repeated
  submissions, and a client can still make one up. Rejected.
- **A random challenge without a signature.** Unique, but the client can still choose it.
  Rejected.
- **Compare the answer with the challenge cookie.** The cookie is no secret and is copied with the
  answer. Not a replay defence.
- **Bind to client IP, User-Agent or network prefix.** Breaks mobile, CGNAT and clients moving
  between networks, is copyable, and turns protection into access control. go-away binds to a
  network prefix; the option to revisit if sharing across networks becomes a problem.
- **Bind challenge and token to the host.** Prevents accepting an admission across domains,
  which is wanted; separate secrets separate sites where needed. Rejected.
- **Store the challenge at issue, as Anubis does.** Needed when the challenge is unsigned, but the
  store then grows with page fetches. Rejected.
- **A Bloom filter for consumed challenges.** False positives deny legitimate first answers.
  Rejected.
- **The answer as POST or with a CSRF token.** A client copies a token as easily; it changes the
  browser flow without solving replay.

## Limitations

- A copied admission is a bearer credential until it expires; the scheme only stops one solve
  from creating more than one token.
- Replays succeed silently: no metric tells a replay from a first answer.
- At the switch to `v1`, and on a node not switched yet, a page issued before is answered with 400
  and solved again.
- A compromised generator secret allows minting challenges and tokens; key compromise is out of
  scope.
- Cookies stay host-only: accepting an admission across domains needs a way to carry it there,
  see `NOT-YET.md`; until then a browser solves once per domain.
- No load test or end-to-end browser test of the `v1` scheme; the browser side is covered by the
  Node vector.
- Of the other products, only Anubis and go-away were read in code; the others from their
  documentation, Hashcash and Privacy Pass from memory.

## Planned improvements

Retiring the `legacy` scheme, and with it `serverIpv4Address`, and carrying an admission to
another domain are parked in `NOT-YET.md`.
