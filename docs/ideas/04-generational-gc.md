# 04: generational Immix (sticky mark bits)

## Why

Measured 2026-12-05, stop-the-world collection time:

| workload | collections | STW | share of wall |
| --- | --- | --- | --- |
| scalino-linkdriver, release-fast link of a mid-sized app (http4s, upickle) | 60 | 12.7s | ~23% |
| scalino-dotc, typecheck of dotc's sources | 16 | 3.3s | ~20% of a release build |
| http4s ember server under wrk | - | 0.2s of 19s CPU | ~1% |

Every Immix collection marks the whole live set again: survivors go back to
"allocated" in the sweep (`ObjectMeta_Sweep`). The linker and the compiler keep
a large, mostly long-lived heap (NIR, trees, symbols) and allocate short-lived
garbage fast, which is the case generations exist for. Servers allocate too
little for it to matter. Since the linker now runs with a small heap
(`GC_MAX_FREE_RATIO=0.7`), it collects more often, and cheap minor collections
would buy that memory back for less CPU.

## Design

Sticky mark bits, as in MMTk's StickyImmix: no copying for promotion.

- **Age is the mark.** A minor collection does not clear marks: survivors stay
  `om_marked`, which now means old. Tracing stops at marked objects already, so
  a minor collection only traces young (`om_allocated`) objects, from the roots
  and the remembered set. Its sweep frees unmarked objects and keeps marked
  ones marked (lines and blocks too). A major collection first turns every mark
  back into "allocated", then runs as today (evacuation included).
- **Remembered set: one card per Immix line (256 bytes).** A write barrier after
  every reference store into the heap dirties the card of the written address.
  A minor collection scans the old objects overlapping dirty cards (object
  starts from the bytemap; for a large object array, only the dirty range) as
  extra roots, then clears the cards.
- **The barrier** (emitted by Lower after a reference `Fieldstore`/`Arraystore`
  and after a `Store` of a reference through a pointer):
  `off = addr - heapStart; if (off < heapReserved) cards[off >> 8] = 1`.
  The range check skips stack objects (escape analysis), zones and C memory.
  Unconditional otherwise: no generation check, no branch on the value.
- **Stores that are not NIR stores** need an explicit barrier call:
  - `System.arraycopy`/`Array.copy` of object arrays (memmove): dirty the range.
  - atomics on references (`CAtomicRef`, `AtomicReference*`, field updaters,
    `VarHandle`): barrier after a successful store/CAS, in the nativelib
    wrapper so every user gets it.
  - objects with a custom tracer (`RTTI_FLAG_HAS_OBJECT_TRACER`): always scanned
    in minor collections (they are few).
  - C code writing references into Scala objects: unsupported, documented.
- **Weak and soft references.** An old reference object is not scanned by a
  minor collection, so one whose referent is young must be remembered: when a
  reference object is promoted with a young referent, it goes on a list that
  every minor collection processes (clear the referent if it died, drop the
  entry once the referent is old).
- **Policy.** Minor by default; major when, after a minor, the heap would grow
  (live old data fills it), every N minors as a backstop, and on `System.gc()`.
  Evacuation only in majors.
- **Opt-in first.** `SCALANATIVE_GC_GENERATIONAL=1` at link time makes Lower emit
  barriers and Generate emit a symbol that tells the runtime they are there;
  without it the collector never runs a minor. Default-on once validated.

## Validation

- `GC_VERIFY_REMSET=1`: after each minor mark, scan every old object; a field
  pointing to an unmarked young object is a missed barrier, reported with the
  class and field, then abort. Run it over the test suites, the community
  build and the self-hosted links.
- Stress: threads storing young objects into old arrays/fields/atomics while
  collecting with a tiny young budget; weak references to young objects.
- `SCALANATIVE_STACK_POISON=1` and EVAC runs, as for every GC change.

## Phases

1. Card table + barriers (Lower, arraycopy, atomics) behind the link-time flag;
   GC unchanged. Measure the barrier cost on dotc/linkdriver/http4s.
2. Minor collections with sticky marks + remembered set + verification mode.
3. Weak references, custom tracers, policy, evacuation in majors only.
4. Validate (verify mode everywhere), measure, default-on.

## Status (2026-12-05)

Phases 1-3 implemented: patches scala-native-0022 (barriers) and 0023 (minor
collections, sticky sweep, parallel mark clearing, evacuation in majors,
`GC_VERIFY_REMSET`). Departures from the plan above:

- Weak references need no list: a reference object only becomes old by
  surviving a collection, which either marks its referent (old) or clears it.
- Evacuation works in majors as it is: copies are marked, so after a major
  every survivor is old and no card is needed.
- Minor collections stop once continuations are used (a suspended stack's
  references are only found through its owner), and do not advance the mark
  cycle that continuations reclaim stacks by.
- Raw pointer stores have no barrier; the pointer-sized C atomics have one.
- Policy: after 4 minor collections, a heap that would need to grow gets a
  major one; an allocation that fails after a minor one gets a major one.

Results, release-fast link of a mid-sized app (http4s, upickle), A/B against
the evacuating default (`GC_MAX_FREE_RATIO=0.7`): GC pause time 11.0s -> 6.4-6.9s,
peak footprint 4.0-4.1GB -> 3.5GB, wall -8%, identical output. Barrier cost on a
server where GC is ~1% of CPU: +6.9% instructions per request, so it stays a
per-program opt-in; `build/00-env.sh` turns it on for the toolchain's own links.
Verified clean: a stress test (atomics, arraycopy, ConcurrentHashMap, ListBuffer),
the generational linkdriver and dotc under `GC_VERIFY_REMSET=1`.
