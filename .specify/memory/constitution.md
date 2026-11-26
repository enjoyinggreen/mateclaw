<!--
Sync Impact Report
Version change: unresolved template -> 1.0.0 (initial adoption)
Modified principles: None; the previous document contained unresolved placeholders.
Added principles:
- I. Identity, Authorization, and Workspace Boundaries
- II. Human Control of Consequential Actions
- III. Durable and Observable Execution
- IV. Stable Integration Contracts and Compatibility
- V. Evidence-Led Quality
Added sections: Technology Stack, Development Workflow, Quality Gates
Removed sections: None
Follow-up TODOs: Confirm the original ratification date.
-->

# MateClaw Constitution

## Core Principles

### I. Identity, Authorization, and Workspace Boundaries
Every request and tool operation MUST resolve its actor, member, and workspace context and
enforce authorization and path boundaries before accessing or changing data. Sensitive operations
MUST pass the configured approval policy. Changes to these boundaries MUST include tests for both
permitted and denied access, including cross-workspace isolation where applicable. These rules
protect user data and prevent integrations from expanding their authority implicitly.

### II. Human Control of Consequential Actions
External, destructive, or otherwise consequential actions MUST honor approval, cancellation, and
denial decisions. Retries and recovery MUST NOT blindly repeat an operation whose side-effect
outcome is uncertain; integrations MUST use idempotency guarantees or require review before retry.
User-visible completion claims MUST reflect verified outcomes. This preserves human control and
avoids presenting uncertain work as safely completed.

### III. Durable and Observable Execution
Long-running work MUST expose explicit progress and terminal outcomes, and persisted work MUST
recover from interruption without discarding known state. Failure, cancellation, and pending-user-
input states MUST remain distinguishable. Operational events MUST support diagnosis while
excluding secrets and data the viewer is not authorized to see. These requirements make recovery
and support reliable without weakening privacy.

### IV. Stable Integration Contracts and Compatibility
Agent runtimes, model providers, channels, plugins, and other replaceable integrations MUST use
explicit contracts that preserve shared authorization, lifecycle, error, and cancellation
semantics. API, event, and persisted-schema changes MUST document compatibility impact and include
appropriate migration or upgrade verification. Provider or runtime failover MUST preserve the
current request's safety and user-visible outcome.

### V. Evidence-Led Quality
Behavior changes MUST include focused tests at the affected unit and system boundaries. Changes to
public APIs, runtime protocols, persistence schemas, or security boundaries MUST include relevant
integration or contract coverage. Tasks explicitly designated for test-driven development MUST
demonstrate a failing test before implementation, then pass the test and complete refactoring.
Specs and reviews MUST verify acceptance criteria with observable evidence rather than claims.

## Technology Stack

| Layer | Technology | Purpose |
|-------|-----------|---------|
| Backend | Java 21, Spring Boot 4.1.1, Spring AI 2.0.1 | Server application and model integrations |
| Agent execution | AgentScope Java 2.0.4 and managed DeepSeek Harness runtime | Native and external agent loops |
| Web console | Vue 3, TypeScript, Vite | Administrative user interface |
| Persistence | H2 for development, PostgreSQL 16 by default in Docker, MySQL supported | Relational storage |
| Build and tests | Maven; npm, Vitest, and Vue TypeScript tooling | Builds, automated tests, and type checks |

## Development Workflow

MateClaw follows specification-driven development using the Spec Kit and SuperSpec pipeline:

1. **Constitution** (`/speckit.constitution`): Establish and maintain governance principles.
2. **Specification** (`/speckit.specify`): Define feature requirements before implementation.
3. **Brainstorming** (`/speckit.superspec.brainstorm`): Challenge assumptions and identify edge cases.
4. **Planning** (`/speckit.plan`): Design the technical approach and check constitutional compliance.
5. **Task decomposition** (`/speckit.superspec.tasks`): Create ordered, verifiable implementation tasks.
6. **Execution** (`/speckit.superspec.execute`): Implement with the required testing discipline.
7. **Review** (`/speckit.superspec.review`): Verify the result against the specification and this
   constitution.

### Workflow Rules

- Implementation MUST NOT begin before the feature specification is approved.
- Every feature specification MUST include at least one brainstorming pass.
- Plans MUST identify applicable principles and explain any apparent conflict before execution.
- Human approval MUST be obtained at phase checkpoints that affect scope, architecture, or
  externally visible behavior.

## Quality Gates

### Testing Requirements

- [ ] **Unit tests**: REQUIRED for changed behavior; no repository-wide coverage threshold is set.
- [ ] **Integration tests**: REQUIRED for changed system boundaries, persistence behavior, and
  authorization or approval flows.
- [ ] **Contract tests**: REQUIRED when a public API, runtime/provider protocol, or shared schema
  changes.
- [ ] **Test-driven development**: REQUIRED for tasks explicitly designated for test-driven
  development; demonstrate RED, GREEN, and REFACTOR.

### Review Requirements

- [ ] **Code review**: REQUIRED before merge; review correctness, tests, security, and compatibility.
- [ ] **Spec compliance**: REQUIRED; verify each acceptance criterion against implementation
  evidence.
- [ ] **Security review**: REQUIRED for changes to authentication, authorization, workspace
  isolation, external input, secrets, or process, filesystem, and network integrations.
- [ ] **Performance review**: REQUIRED when a change affects a latency- or resource-sensitive path;
  include measurements against a stated workload or baseline.

### Deployment Gates

- [ ] All required tests and build checks pass for the affected modules.
- [ ] All required review items are resolved.
- [ ] Constitution compliance is verified, and approved exceptions are recorded.
- [ ] Database and runtime upgrades include compatibility verification and documented recovery
  steps for supported deployment profiles.

## Governance

This constitution governs all development activities and takes precedence over conflicting
implementation preferences. Amendments MUST be proposed with a documented rationale, reviewed by
project maintainers, and checked for impact on applicable specifications, plans, and workflows.
Changes that affect existing deployments MUST include a compatibility or migration plan.

The version follows semantic versioning: MAJOR denotes backward-incompatible governance or
principle changes; MINOR denotes new principles or materially expanded guidance; PATCH denotes
clarifications and non-semantic refinements. The last-amended date changes with every approved
amendment.

Every specification, plan, and implementation review MUST check applicable principles. Any
non-prohibited exception MUST record its rationale, scope, approving maintainer, and expiry.
Exceptions MUST NOT weaken identity, authorization, workspace-isolation, or required approval
controls. Reviewers MUST request evidence for compliance rather than treating an unchecked
declaration as proof.

**Version**: 1.0.0 | **Ratified**: TODO(RATIFICATION_DATE): original adoption date unknown | **Last Amended**: 2026-10-29
