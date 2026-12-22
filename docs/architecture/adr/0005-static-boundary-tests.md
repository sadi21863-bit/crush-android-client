# ADR-0005: Static boundary tests as a compiler-independent ratchet

- **Status:** Accepted (2026-12-22)
- **Context:** With package-first layers in one module (ADR-0001), the Kotlin
  compiler does not prevent a new file from importing the shell or another
  feature, or from constructing an execution authority.

## Decision

Add `app/src/test/java/com/crush/mobile/architecture/ArchitectureBoundaryTest.kt`:
a JVM test that scans the **main** source set's `import com.crush.mobile.*`
statements and constructor call text. It asserts:

1. CORE imports only CORE.
2. CHAT imports only CORE + CHAT.
3. CODE imports only CORE + CODE.
4. CHAT/CODE contain no constructors for execution authorities, engines,
   project store/trust or review history.
5. Chat conversation-only policy is intact and not inherited by Code
   (see [ADR-0004](0004-chat-conversation-only-policy.md)).

## Consequences

- New files/packages must be classified; an unexpected import fails the suite
  with the offending `path -> import` list.
- The scan is lexical: it will not catch fully-qualified references without an
  import or reflection. Wildcard and aliased imports are included in the scan.
  The compiler plus code review remain part of the guard.
- The test reads `app/src/main/java/...` relative to the Gradle working dir, so
  it works from both module and repo-root invocations (walks up until found).

## Rejected alternatives

- **Konsist/ArchUnit dependency:** adds a test dependency and DSL for a small,
  transparent check; not justified for this codebase.
- **Gradle module boundaries:** rejected in ADR-0001.
- **No automated check:** the baseline shows direct `AppContainer` imports
  re-entered easily; a ratchet is required to keep the direction.
