# Build machine profiles

`image/build-config.json` describes the product build: output directory, Docker container and
volume names, pinned builder image and status report. It is sealed into every input snapshot
and into the kernel cache key.

Machine resources live in [`tooling/build-machines/`](../tooling/build-machines), one JSON file
per host:

| Key | Meaning |
| --- | --- |
| `cpuQuota`, `memoryGiB`, `memoryAndSwapGiB` | `docker run --cpus/--memory/--memory-swap` for the build container |
| `ninjaJobs` | `m -j` (must not exceed `cpuQuota`) |
| `soongGoMemoryLimitGiB`, `soongGoMaxProcs` | `GOMEMLIMIT` / `GOMAXPROCS` for Soong (must fit inside the container) |
| `r8SerialGc` | `TAKU_R8_SERIAL_GC`: force R8 onto the serial GC |

Pick the profile per host with `TAKU_BUILD_MACHINE=<name>`. Without it, the product's
`defaultMachineProfile` (`macmini-m4-pro-64g`) applies, which keeps the earlier Mac mini values
(8 CPU, 36 GiB, 8 jobs, serial-GC R8). The controller records the profile name and every value in
`run-input.json`, and `image/build.sh` reads them from there instead of from the snapshot. Changing
a machine profile therefore never changes a snapshot digest, a kernel cache key or a
product build identity. `scripts/image_build_config.py` rejects resource keys in
`build-config.json`, unknown keys and limits that do not fit.

`retry`, `resume`, `verify` and `rebuild` normally keep the previous container's CPU/memory
limits. If `TAKU_BUILD_MACHINE` is set, the chosen profile's limits replace them. Either way the
controller checks that `ninjaJobs`/`soongGoMaxProcs` fit the CPUs and `soongGoMemoryLimitGiB`
stays below the container memory before starting. A mismatch stops with a message naming the
profile. Updater, Google-apps and telephony previews record the same complete settings in their
own `run-input.json`.

Retries of an older snapshot keep working: their sealed `build.sh` still reads the old
`build-config.json` inside that snapshot.

## Profiles

- `macmini-m4-pro-64g`: home M4 Pro Mac mini under Docker Desktop + Rosetta. These values are
  measured, see [android17-baseline-2026-10-20.md](archive/android17-baseline-2026-10-20.md).
- `cloud-c3d-standard-60`: native amd64 GCE builder. It leaves about 4 vCPU and 35 GiB for the host and
  uses the JVM default GC for R8. **No full build has run with this profile yet.** Record the first
  run's peak memory and stage durations before calling it validated.

## Cloud builder control

`scripts/cloud-builder-control.py` is the only automated control plane for the cloud builder.
It runs in `.github/workflows/taku-cloud-control.yml` on `main` with GitHub OIDC/WIF and does
only `status`/`start`/`stop` of one pinned instance (`taku-os-builder` in
`diesel-ally-502307-h5/asia-east1-a`, id `8380192091917522630`). It seals the external IP to the
caller's public key and never holds SSH keys or deletes artifacts. The pins are deliberate: pointing it at
another VM means a reviewed change to those constants and to `tests/cloud-builder-control.test.py`,
not a configuration value. The machine profile only describes how many resources a build
may use on whatever host it lands on. Choose `cloud-c3d-standard-60` there.

## Siso and R8 GC: current findings

- **Ninja vs Siso**: `image/build.sh` sets `SOONG_NINJA=ninja` because the long-running Go Siso
  process got stuck in Rosetta's signal handling on the Mac mini. That cause does not exist on a
  native amd64 builder, but no Siso build has been measured there. Keep Ninja until a cloud A/B
  (same snapshot, warm cache, `SOONG_NINJA` unset vs `ninja`) records wall time and
  `build.trace.gz` critical paths.
- **R8 GC**: serial GC was added as a crash workaround inside a 36 GiB container (see the baseline
  doc). The cloud profile turns it off (`r8SerialGc: false`), so R8 uses the JVM default (G1). Its
  effect on R8 wall time and peak RSS has not been measured. The first cloud build should
  compare `m` duration and container peak memory against a run with `r8SerialGc: true`.
