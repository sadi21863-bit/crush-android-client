# Architecture Decision Records

Decisions made while enforcing the Core/Chat/Code boundaries on branch
`chatviewmodel-split` (2026-12-22). Each ADR records context, decision,
consequences and the alternatives rejected.

| ADR | Decision |
|---|---|
| [0001](0001-package-first-layers.md) | Package-first layers inside one Gradle module |
| [0002](0002-feature-owned-ports.md) | Feature-owned ports implemented by the APP composition root |
| [0003](0003-app-scoped-execution-ownership.md) | Execution stays app-scoped; one Chat controller; narrow Code port |
| [0004](0004-chat-conversation-only-policy.md) | Chat conversation-only policy stays at the CORE engine boundary; Code does not inherit it |
| [0005](0005-static-boundary-tests.md) | Static boundary tests as a compiler-independent ratchet |

Related architecture docs: [CORE-CHAT-CODE.md](../CORE-CHAT-CODE.md),
[DEPENDENCY-GRAPH.md](../DEPENDENCY-GRAPH.md),
[MIGRATION-STATUS.md](../MIGRATION-STATUS.md).
