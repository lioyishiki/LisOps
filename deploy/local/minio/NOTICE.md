# MinIO source and license

This image contains MinIO, distributed under the GNU Affero General Public
License, version 3. The unmodified upstream license is included as `LICENSE`.

The exact upstream source is MinIO release
`RELEASE.2025-10-15T17-29-55Z`, commit
`9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a`:

- Source: https://github.com/minio/minio/tree/9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a
- Archive: https://proxy.golang.org/github.com/minio/minio/@v/v0.0.0-20251015172955-9e49d5e7a648.zip
- Build recipe and checksums: `deploy/local/build-minio.ps1` and
  `deploy/local/minio/source.lock.json` in this repository.

MinIO source code is not modified by this recipe. The build embeds the release,
commit and copyright-year values and uses the flags recorded in `build-info.json`.
The dependency module list and checksum manifest are included as
`/usr/share/minio/dependencies.json`. The image's source lock and build metadata
are in the same directory.

Retain the license, notices, complete corresponding source, and reproducible build
instructions when distributing a binary or image, and comply with AGPL network-use
source obligations where applicable. The upstream URL alone is not a substitute
for fulfilling the distributor's source obligations. Temporary build cleanup does
not remove these obligations.
