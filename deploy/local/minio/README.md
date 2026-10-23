# Build MinIO locally

The build uses the fixed upstream release `RELEASE.2025-10-15T17-29-55Z`,
Go **1.27.3**, and a digest-pinned Alpine 3.22 base image. It targets a
**linux/amd64 Docker daemon**. PowerShell 7, Go and Docker must be on `PATH`;
`-GoExecutable` accepts an alternative Go executable path.

From the repository root:

```powershell
pwsh -File deploy/local/build-minio.ps1
```

`-ValidateOnly` checks the source lock, Dockerfile base reference and bundled
license without downloading source, calling Docker or creating a build directory.
`-CheckTools` additionally launches the resolved Go and Docker executables to
check the exact compiler and selected daemon platform, then exits without building.

`-GoProxy https://goproxy.cn` selects an alternative module proxy while retaining
the Go checksum database. The script changes only its process environment and
restores it before returning. It never runs `go env -w`.

To use an isolated image tag, new build directory, and Docker endpoint:

```powershell
pwsh -File deploy/local/build-minio.ps1 `
  -Image lisops/minio:local-test `
  -BuildRoot "$PWD/deploy/local/.build/minio-test" `
  -DockerContext desktop-linux
```

Use `-DockerHost` instead of `-DockerContext` when selecting a daemon by its host
endpoint. They are mutually exclusive. The selected endpoint applies to every
Docker operation in the script. The script does not change the current Docker
context. Omit both to use Docker's existing endpoint selection.

The build verifies the source module's Go checksums, archive SHA-256, `go.mod`,
`go.sum`, license, dependency cache integrity, base image digest and architecture.
`source.lock.json` contains the exact source URL and hashes. The upstream release
reference is recorded there and resolves to the full pinned commit. Floating
source branches, automatic compiler downloads and the `latest` image tag are
rejected.

Compilation uses an independent source/module/build cache. Docker builds with
`--no-cache --pull`, a fixed base digest and no network access in build steps.
After building, the script runs `--version` and checks UID/GID **10001:10001**
without a network. The image includes the license, source lock, dependency
manifest and build information.

The verified module-cache source stays read-only. The build compiles a private
writable copy. Go may complete missing `go.sum` entries using the active checksum
database, while every original entry and the exact `go.mod` must stay unchanged.
The completed `resolved-go.sum`, its SHA-256 and the number of added entries are
recorded with the build; the original upstream `go.sum` hash remains in the lock.

Successful output is written to `minio/build-info.json` and
`minio/dependencies.json`; both are generated files. Use `-BuildInfoPath` and
`-DependencyManifestPath` to put them elsewhere. The external build information
records the verified image ID, source/binary/recipe hashes, compiler, platform,
runtime identity and cleanup result. Metadata inside the image records inputs
before the image is produced; its own image ID cannot be embedded in itself.

`BuildRoot` must not already exist. The default is a new random directory under
`deploy/local/.build`. On success, only that newly created directory is removed
after its path and ownership marker are checked again. This removes the source,
binary and independent Go caches. On failure it is retained for diagnosis, the
script exits nonzero and the external build information is marked `failed`.
Choose a new directory when retrying. Build execution is limited to 30 minutes;
`-TimeoutSeconds` can reduce this limit. Docker's downloaded base layers remain
in the selected daemon.

For checksum rejection testing, copy `source.lock.json`, change only its
`sourceArchiveSha256`, and pass that copy using `-LockFile`. The real downloaded
archive must then fail verification before compilation or image creation. To
test download failure, select a new build directory and an unreachable loopback
proxy using `-GoProxy http://127.0.0.1:1`; the script must fail and retain its
diagnostic directory. Give each attempt a distinct image tag and metadata path
to keep its results separate.

See [NOTICE.md](NOTICE.md) for the fixed upstream source and license obligations.
