# Eucalypt Development Guide for LLMs

## Project Overview

Eucalypt is a Reagent-compatible frontend library for Squint ClojureScript that replaces React with a lightweight DOM reconciler. The goal is to match a subset of the Reagent 1.0 API while optimizing heavily for:

1. **Small compiled size** (~10k target)
2. **Minimal lines of code**
3. **Exact behavioral parity with Reagent 1.0**

## Current Development Phase

We are working towards basic Reagent 1.0 parity by:
- Porting the Preact test suite (matching Reagent behavior where it differs)
- Building a test harness to verify against real Reagent 1.0
- Supporting browser-based testing for edge cases

## Architecture

### Core Concepts

- **Ratoms**: Reactive atoms that track watchers and trigger re-renders
- **Watchers**: Functions that re-run when ratoms change
- **Render State**: Per-component state tracking (active, positional keys, namespace, runtime)
- **Runtime**: Global state for a render tree (component cache, pending watchers, subscriptions)
- **Normalization**: Converting hiccup forms into a canonical component representation
- **Reconciliation**: Patching DOM to match new hiccup (keyed diffing, ref handling, namespace management)

### Key Files

- `src/eucalypt.cljs` - Main library (single file)
- `src/test/src/*.test.cljs` - Vitest test suite
- `src/test/reagent-runner/` - Test harness for verifying against real Reagent
- `scittle-testing/` - Browser-based testing examples

## Testing Strategy

### 0. Logging

- Use `js/console.log` for all debugging output.
- `th/log` is deprecated and should not be used in new code.

### 1. Unit Tests (Vitest + Happy-DOM + Squint)

**Environment:** Tests are compiled with Squint ClojureScript and run against Eucalypt in Vitest using Happy-DOM.

```bash
# Preferred quiet test run (minimal output on pass, failure tail on fail)
./optimization-agent/checks.sh

# Run a single test quietly (matches filename substring)
./optimization-agent/checks.sh snake_game_over

# Raw vitest runners
pnpm test | grep -v squint
pnpm test snake_game_over | grep -v squint
```

### Context Hygiene

To keep context small and avoid noise:

- Use `./optimization-agent/checks.sh` instead of raw `pnpm test` when iterating.
- Use `./optimization-agent/measure.js` to check all artifact sizes, `src/eucalypt.cljs` character count, and compiled bloat breakdown.
- Do not read `docs/*.html`, `node_modules/`, lockfiles, or `test-results.json`.
- When debugging a failing test, run `./optimization-agent/checks.sh <substring>` rather than dumping the full suite.

Write tests in `src/test/src/*.test.cljs` following the pattern in existing tests.

**Important:** After triggering DOM events (clicks, input changes, etc.), use `(th/wait-for-render)` and chain assertions in the `.then` callback. Reagent batches updates asynchronously via `requestAnimationFrame`, so the DOM won't update immediately. While Eucalypt updates synchronously, using `wait-for-render` ensures tests work correctly with both libraries.

Example:
```clojure
(.click button)
(-> (th/wait-for-render)
    (.then (fn []
             (th/assert-equal (.-textContent element) "expected"))))
```

### 2. Reagent Runner (Verification)

Located in `src/test/reagent-runner/`, this runs the same `.test.cljs` files using Scittle + real Reagent (in Happy-DOM via `nbb`) instead of Squint + Eucalypt.

**Purpose:** Compare Eucalypt's behavior against canonical Reagent behavior. If a test passes in one runner and fails in the other, either:
1. Update the test to match canonical Reagent behavior
2. Fix Eucalypt to match Reagent's behavior
3. Create a browser test (see below) to verify ground truth

```bash
# Run all tests against real Reagent (skips eucalypt_extensions.test.cljs)
pnpm test:reagent-all

# Run a single test file against real Reagent
pnpm test:reagent src/test/src/snake_game_over.test.cljs
```

You can also pass small standalone `.cljs` scripts to `pnpm test:reagent` to check specific Reagent behaviors.

### 3. Browser Testing (Ground Truth)

When unit tests or reagent-runner results are unclear, create a Scittle test app for the user to verify in their browser.

**Structure:** Create a subdirectory under `scittle-testing/` for each feature being tested.

Example: `scittle-testing/my-feature/index.html` and `scittle-testing/my-feature/test.cljs`

1. Create a subdirectory: `scittle-testing/my-feature/`
2. Create `index.html` with Scittle + Reagent loaded (see `scittle-testing/index.html` for template)
3. Create `test.cljs` with the test scenario
4. User runs `josh` (live-reloading Scittle server) and opens the test in browser
5. Document findings in LOG.md

Example HTML structure:
```html
<!DOCTYPE html>
<html>
  <head>
    <script src="https://cdn.jsdelivr.net/npm/scittle@latest/dist/scittle.min.js"></script>
    <script src="https://cdn.jsdelivr.net/npm/react@17.0.2/umd/react.production.min.js"></script>
    <script src="https://cdn.jsdelivr.net/npm/react-dom@17.0.2/umd/react-dom.production.min.js"></script>
    <script src="https://cdn.jsdelivr.net/npm/scittle@latest/dist/scittle.reagent.min.js"></script>
    <script type="application/x-scittle" src="test.cljs"></script>
  </head>
  <body>
    <div id="app"></div>
  </body>
</html>
```

## Code Optimization Guidelines

### Size Optimization

**Always check compiled size after changes.** The build command logs the gzipped size of the artifacts:

```bash
pnpm build | grep -v squint | grep gzip:
```

Target: ~10k gzipped

When two implementations pass all tests:
- Choose the one with smaller compiled size
- Choose the one with fewer lines of code
- Prefer clever, concise solutions over verbose ones

### Code Style

- Look for opportunities to reduce duplication
- Eliminate boilerplate where possible
- Use threading macros (`->`, `->>`) when they reduce nesting
- Inline small helper functions if they're only used once
- Prefer `cond` over deeply nested `if` when there are multiple branches

### Common Patterns

**Ratom deref tracking:**
```clojure
(ensure-watcher-registered! host watchers-atom)
```

**Binding watchers:**
```clojure
(with-watcher-bound normalized-component render-state
  (fn [] ...))
```

**Namespace handling:**
```clojure
(next-namespace current-ns tag-name)
```

**Keyed Metadata (Squint specific):**
```clojure
;; ❌ DO NOT USE reader metadata in Squint
^{:key id} [:div] 
;; ✅ ALWAYS USE with-meta
(with-meta [:div] {:key id})
```

## Reagent API Implementation Status

### Implemented
- `atom` - Reactive atoms
- `render` - Mount components to DOM
- `cursor` - Cursors into atoms
- `reaction` - Derived reactive values

### Planned
- `with-let` - Component-local state
- `:dangerouslySetInnerHTML` - Raw HTML (already supported)
- Additional lifecycle hooks (currently only `:component-will-unmount` via `:ref`)

### To Verify
Check if Reagent 1.0 supports these, then implement if needed:
- `:onClick` (camelCase event handlers)
- Other Reagent API functions from `reagent-core-api.md`

## Future Work

### ClojureScript Compatibility

Goal: Make Eucalypt work in both Squint and ClojureScript.

Approach (to be tested):
- Use `name` to convert keywords to strings at tag boundaries
- In Squint, shim `name` as `identity` (keywords are already strings)
- May need to convert `eucalypt.cljs` to `eucalypt.cljc` for macro support
- Squint will use the compiled `.mjs` artifact
- ClojureScript will use `eucalypt.cljs` directly

Document findings in LOG.md as we explore this.

## Workflow

1. **Write a failing test** - Either unit test or reagent-runner verification
2. **Implement the fix** - Keep it minimal and concise
3. **Verify tests pass** - Run `pnpm test`
4. **Check compiled size** - Ensure it hasn't grown unnecessarily
5. **Document learnings** - Add to LOG.md if you discovered something important

## When Stuck

1. Check if Reagent 1.0 actually supports the feature (test with reagent-runner)
2. Create a Scittle test app to verify behavior in browser
3. Look at Preact test suite for similar test cases
4. Document the issue in LOG.md with findings
5. Ask the user for clarification

## Resources

- `.context/reagent-core-api.md` - Full Reagent API reference
- `.context/squint-considerations.md` - Squint vs ClojureScript differences
- `todo-preact-tests-port.md` - Test cases to port from Preact
- `README.md` - User-facing documentation
