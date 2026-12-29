# Elide GraalVM API reference

`https://graalvm.elide.help` serves the API reference of each fork release. It covers the SDK and Truffle modules that Oracle publishes as GraalVM's API docs (`SITE_MODULES` in `../apidocs.py`). elide-dev/doclet renders it with its packaged `graalvm` theme (`theme.json` extends it), and its catalog makes it versioned. The same renderer produces the `-javadoc.jar` files of the release (the `javadoc` job of `elide-release.yml`).

## How the catalog is built

1. `mx maven-deploy` writes the artifacts to a local directory.
2. `apidocs.py jars` renders each documented artifact from its `-sources.jar`. It uses the packages that mx documented (from the `element-list` of mx's javadoc jar), `--snippet-path` set to the suites' source roots, and links to the JDK and to sibling modules.
3. `apidocs.py fetch-site` downloads every version listed in the live site's `versions.json`, from `https://static.elideusercontent.com/graalvm/apidocs-archive/<version>.tar.gz` (R2 bucket `elide-userdata-public`), or from the site's own `_archive/` for versions published before the archives moved. A version with no archive falls back to the doclet-rendered javadoc jars on maven.elide.dev.
4. `apidocs.py site --archive-out <dir>` builds the catalog (`dev.elide.apidocs.render.Catalog`) into a new directory, and writes the version archives that R2 lacks to `<dir>`.
5. The archives are uploaded to `elide-userdata-public/graalvm/apidocs-archive/`. Everything under that prefix is build input only: its size is the cost of the history, and an archive can be deleted once its version leaves the catalog.
6. `wrangler deploy --assets <site>` deploys it from this directory. The Worker is `graal-apidocs` on the Elide account, with the custom domain `graalvm.elide.help`.

`.github/workflows/elide-apidocs-site.yml` runs these steps for each `gvm-elide-<version>` tag. A `-dryrun` tag, or a dispatch without `deploy`, builds only.

## Secrets

Deploying needs the `CLOUDFLARE_API_TOKEN` repository secret: an account API token with **Workers Scripts: Edit** on the Elide account and **Workers Routes: Edit** on the `elide.help` zone. It also uses the existing `CLOUDFLARE_ACCOUNT_ID` secret, and `R2_ACCESS_KEY_ID` and `R2_SECRET_ACCESS_KEY` to upload the version archives. Without the token, the workflow builds the site and uploads it as an artifact (`apidocs-site-<version>`, kept 14 days); on a release tag it then fails with an error saying that graalvm.elide.help is stale. Deploy that artifact by hand (`wrangler deploy --assets <site>` from this directory) to catch up.

## By hand

From a graal checkout with Labs JDK 25 as `JAVA_HOME`, Node.js on `PATH` and an elide-doclet jar (`https://maven.elide.dev/dev/elide/elide-doclet/<version>/elide-doclet-<version>.jar`, the version the workflow pins):

```sh
cd truffle && mx build && mx maven-deploy --all-suites --version-string "$V" \
  --licenses GPLv2-CPE,UPL,MIT,BSD-new,Apache-2.0,ICU,PSF-License local "file://$OUT/maven" && cd ..
python3 ci/elide/apidocs.py jars --repo "$OUT/maven" --version "$V" --doclet "$DOCLET" \
  --out "$OUT/modules/$V" --snippet-path "$(find sdk/src truffle/src -mindepth 2 -maxdepth 2 -type d -name src | paste -sd:)" \
  --only polyglot,collections,word,nativeimage,webimage-preview,polyglot-tck,truffle-api,truffle-nfi,truffle-tck --no-replace
python3 ci/elide/apidocs.py fetch-site --out "$OUT/old" --skip "$V" --list "$OUT/versions.txt"
python3 ci/elide/apidocs.py site --out "$OUT/site" --doclet "$DOCLET" --archive-out "$OUT/archive" --archive-replace "$V" \
  "$V=$OUT/modules/$V" $(cat "$OUT/versions.txt")
for f in "$OUT"/archive/*.tar.gz; do
  npx wrangler r2 object put "elide-userdata-public/graalvm/apidocs-archive/$(basename "$f")" --file "$f" --remote
done
(cd ci/elide/apidocs && npx wrangler deploy --assets "$OUT/site")
```
