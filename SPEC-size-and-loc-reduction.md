# LLM Directive: Complexity, LoC, and Artifact Size Reduction

## Role and Goal

You are an expert ClojureScript / JavaScript optimization engineer.
Your task is to iteratively execute this specification to reduce the complexity, lines of code (`cloc`), and compiled/gzipped artifact size of `src/eucalypt.cljs` while strictly preserving 100% test parity with both the Vitest suite and the Reagent 1.0 verification harness.

## Critical Rules of Execution

1. **Strictly One Task per Iteration**:
   - Pick the FIRST unchecked item (`- [ ]`) from the Ordered Checklist.
   - Do NOT combine multiple numbered checklist items in a single iteration.
   - Do NOT skip ahead.
2. **Execute and Verify Every Turn (MANDATORY)**:
   - In each turn, make the code modification for the current task.
   - You MUST output the complete single copy-paste bash block containing ALL 5 verification commands. Never omit commands 4 or 5 or ask the user to run only a subset.
   - Only consider an item complete if both test suites pass with ZERO failures and the code/artifact metrics have not regressed.
3. **Commit Every Verified Improvement**:
   - Once all 5 checks succeed with zero failures and verified metrics, propose a git commit command for the change.
   - The commit message MUST follow the project's commit history style (inspect `git log` if unsure; use concise ASD-STE100 technical summaries like `refactor: deduplicate vector dom-a replacement in patch`).
4. **Rollback on Regression**:
   - If a change causes any test to fail or increases artifact size without justification, revert the change and rethink the approach before proceeding.
5. **Maintain Parity and Squint Compatibility**:
   - Remember Squint differences (keywords compile to strings, maps compile to plain JS objects, reader metadata `^{:k v}` is NOT supported so use `with-meta`, no runtime macros).
   - Maintain 100% behavioral parity with Reagent 1.0.
   - Keep existing debugging statements unless explicitly instructed by the user to remove them.
6. **Update This Specification Every Turn**:
   - After successfully verifying a task, mark its checkbox as completed (`- [x]`).
   - Record the updated metrics (LoC, gzip sizes) in the "Iteration History & Metrics Progress" section before moving to the next item.

## Commands to Run Every Turn

Every turn proposing code changes MUST conclude with a single bash block containing exactly these commands:

```bash
pnpm test | grep -v squint && pnpm test:reagent-all && pnpm build | grep -v squint | grep gzip: && cloc src/eucalypt.cljs && gzip -c eucalypt.mjs > eucalypt.mjs.gz && ls -lh eucalypt.mjs eucalypt.mjs.gz && rm eucalypt.mjs.gz
```

## Baseline Metrics (Starting Point)

- `src/eucalypt.cljs` cloc: 845 lines of code (116 blank, 11 comment)
- `eucalypt.mjs.gz` gzipped size: 13K
- Demo bundles (gzipped): `index.html` 19.44 kB, `small.html` 14.27 kB, `games.html` 16.35 kB
- Test suite: 54 passed (54) files, 196 passed (196) tests

## Ordered Checklist (Execute Sequentially from 1 to 12)

- [x] **1. Fix and deduplicate `vector? dom-a` replacement branch in `patch`**
  - In `patch`, `(run! remove-node-and-unmount! dom-a)` is currently called twice when `(vector? dom-a)` is true, including once before `(.insertBefore parent new-node (first dom-a))`. Insert `new-node` before the first node of `dom-a` first, then remove and unmount `dom-a` once.

- [ ] **2. Deduplicate `ISwap` arities on `RAtom` and `Cursor`**
  - Have `Cursor` delegate `-swap!` through a single helper or `-reset!` instead of repeating the `swap! the-ratom (fn [state] (assoc-in state path ...))` pattern across all four arities.

- [ ] **3. Simplify `:ref-queue` to a plain JS array**
  - Store `:ref-queue` as a plain array (`#js []` or vector) on `@runtime` instead of a nested `core-atom`, using `.push` in `queue-ref!` and `.splice` in `flush-refs!`.

- [ ] **4. Inline trivial single-use wrapper functions**
  - Inline tiny single-use or pass-through helpers (`render-state-runtime`, `runtime-component-cache`, `update-component-cache!`, `runtime-mounted-info`, `assoc-runtime-mounted-info!`, `update-mounted-info!`, `component-spec?`, `component-vec?`, `get-hiccup-children`, `text-like?`) to eliminate function-declaration overhead in compiled JS.

- [ ] **5. Simplify namespace lookup tables and helpers**
  - Replace the multi-step `namespaces`, `entry-tag->namespace`, `uri->namespace`, `namespace-uri`, `normalize-namespace`, `namespace-key`, and `next-namespace` transformations with direct constants and a concise `next-namespace` lookup.

- [ ] **6. Audit single-use `squint-cljs/core.js` functions for tree-shaking**
  - Replace single-use or heavy core functions (e.g. `random-uuid`, `fnil`, `keep`, `mapcat`, `not-empty`) with simpler expressions so Vite/Rollup tree-shakes unused helpers from `squint-cljs/core.js`.

- [ ] **7. Streamline Hiccup/DOM helpers**
  - Condense `parse-hiccup`, `patch-children`, `patch`, `set-value!`, and `apply-ref-change` by reducing intermediate bindings and collections while preserving exact Reagent 1.0 parity.

- [ ] **8. Simplify component instance caching (`:component-instances`)**
  - Use a flat `js/Map` keyed by `instance-key` (or a composite key) instead of nested two-level maps (`a-fn -> instance-key -> instance`), making `fetch-or-create-component-instance` and `cleanup-unmounted-instances!` much shorter.

- [ ] **9. Store subscriptions directly on `instance` (eliminate global `:subscriptions` map)**
  - Track subscribed `watchers-atom`s directly on each component `instance` (e.g. a `js/Set` on `instance`) instead of maintaining the two-level `(:subscriptions @runtime)` map, simplifying `ensure-watcher-registered!` and `remove-watchers-for-component`.

- [ ] **10. Single-root state per `runtime` (eliminate `:mounted-components` map)**
  - Store `:component`, `:hiccup`, `:dom`, `:container`, and `:base-namespace` directly on `@runtime` instead of inside a `:mounted-components` map keyed by `root-component`, eliminating root-key lookup and cleanup logic.

- [ ] **11. Consolidate root render/update execution**
  - Unify the shared orchestration across `do-render`, `modify-dom`, and `render-into-container` into a single helper that handles `create-render-state`, `fully-render-hiccup`, `cleanup-unmounted-instances!`, `flush-refs!`, and `:active` state reset.

- [ ] **12. Final verification and summary**
  - Run all verification commands one final time, report the cumulative reductions across all metrics, and confirm that all 12 items have been checked off.

## Iteration History & Metrics Progress

| Step | Completed Item | `src/eucalypt.cljs` cloc | `eucalypt.mjs.gz` | Vitest Status | Reagent Status |
| :--- | :--- | :--- | :--- | :--- | :--- |
| Baseline | None | 845 | 13K | 196 passed | 54 passed |
| 1 | Deduplicate vector dom-a unmount in patch | 844 | 13K | 196 passed | 54 passed |
