# CI and build decisions, January 2027

What was decided for saiku#2803 to saiku#2807 where the change is not exactly what the issue
suggested.

- **The image push job has no environment (#2804).** `packages: write` comes with the run's own
  token, so an environment does not limit it: a pull request that edits the workflow can leave the
  line out. An environment would also change the OIDC subject, and the Chainguard identity would
  then refuse the base image (`docs/docker-chainguard-evaluation.md`). What protects the demo is the
  check on the VM: only an image with a build record of `docker.yml`, on `development`, for a push
  is run. The job that moves the demo tag does name an environment, `demo-image`. It has an effect
  only once it is limited to the `development` branch in the repository settings.
- **Hive pull requests still get an image and a preview (#2806).** A maintainer approves the issue
  text, and an edit by anyone without write access now withdraws that approval. Previews run on a
  separate box that only the tailnet reaches.
- **Caches (#2806).** The image build, the release check, the nightly run and the quality report
  restore no Maven cache. In `ci.yml` only pull request runs do; the merge queue and pushes do not.
- **The release build keeps the Chainguard token (#2805).** Maven needs it for plugins during the
  build, and it can only download public libraries. The GitHub Packages token is gone before the
  build starts.
- **Old libraries (#2807 c).** Result of the OSV database on 2027-01-01:

  | Artifact | Known issues | Decision |
  | --- | --- | --- |
  | `commons-httpclient` 20020423 | GHSA-3832-9276-x7gf | not in the product; entry removed from the BOM |
  | `batik-js` 1.8 | none | not in the product; entry removed from the BOM |
  | `dom4j` 1.6.1 | GHSA-6pcc-3rfx-4gpm, GHSA-hwj3-m3p6-hj38 | comes with Mondrian and is in the launcher; handled in the Mondrian fork |

- **Third-party repositories (#2807 b).** The Apache snapshot and Atlassian repositories supplied
  nothing and are removed.
