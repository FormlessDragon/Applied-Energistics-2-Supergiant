# TDS planning regression

`plansnapshot_tds.json` is the unchanged exported recipe and inventory snapshot. Its SHA-256 is
`16fa2f507a673f0e7a31578a13d0408c627af49f7dff20d07922591ba5d53852`.

`plansnapshot_tds_baseline.json` stores the previously independently verified plan costs and recipe counts.
Before extracting this reference, the existing test reproduced the frozen complete-plan signature
`d6baf4a2466039a1fc3529f008f50fd4117cabea2de53ad784a7d94bf50b32c5`.
The reference has 2468 recipe types and 115738316059 executions, uses 2191 inventory material types,
and reports 62 missing material types. Missing inventory is an expected planning result.

Both snapshot tests run in the ordinary Gradle `test` task without environment variables or external files.
The service test drives the real calculation service and verifies cold and cached plans by replay.
The warmed test uses a worker, warms at least eight calculations per mode, and measures five samples
with fresh planner caches and five with reusable caches. Class loading extends warmup when possible.
Worker wall time excludes explicit planner pauses. CPU time, class loading and GC are also reported.
Fixture loading, inventory snapshot construction, replay and serialization are outside the warmed timer.
Timing and class-loading noise never determine whether a plan passes.

Every accepted plan must produce the requested output and pass execution replay. Relative to the frozen
reference, no material may have a greater shortage or greater total external supply (stock plus shortage
plus emitted supply). Emitted supply, recipe type count and total recipe executions must also not increase.
All costs may stay equal or decrease. Tradeoffs between different materials or between recipes and materials
are intentionally rejected because the dataset supplies no exchange rates for those costs.

Tests never rewrite the reference. Runtime reports and execution certificates go under `build/`.
Run `./gradlew test` to include this regression in the full suite, or use
`./gradlew test --tests 'ae2.crafting.CraftingSnapshot*'` to select the snapshot tests.
