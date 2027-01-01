# How to publish a new version

1. Update `CHANGELOG.md`. If the version number changes, change it in the `pom.xml`, `MANIFEST.MF`, `feature.xml` and
   `category.xml` files and in `README.md`.
2. Merge into `master` and check that the `kotlin-eclipse` workflow succeeds.
3. Install `kotlin-eclipse-plugin.zip` built by the workflow into a clean Eclipse and try it.
4. Tag the commit and create a GitHub release with the zip.
5. Run the workflow **publish-update-site** (Actions tab). It replaces the update site at
   <https://kaban77.github.io/kotlin-eclipse/> with the build of the selected branch.
6. Check **Help > Install New Software...** with that address.
7. Update the version in the Marketplace listing, see `docs/marketplace-listing.md`.

Before the first publication: choose **GitHub Actions** in the repository **Settings > Pages > Source**.
