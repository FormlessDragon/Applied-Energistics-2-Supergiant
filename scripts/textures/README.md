# Lossless texture optimization

`Optimize textures losslessly` runs on every push to `main` (including merged PRs),
and can be started manually on `main`. It checks **all Git-tracked PNG/APNG files**,
including `logo.png`, rather than relying on the last commit's diff or GitHub's
changed-file limits. The repository currently uses PNG textures; JPEG, GIF, WebP,
SVG and texture `.mcmeta` files are not converted or rewritten.

## Processing records

The workflow creates or updates one **draft PR** from
`codex/automated-lossless-textures` to `main`. It commits both optimized textures
and `.github/texture-optimization.json`. Each record contains the input and output
SHA-256, byte sizes and winning optimizer. Records are committed even for textures
that cannot be reduced, so those files do not get retried forever.

- No manifest on the first run: process every tracked PNG/APNG, including all
  existing textures. There is deliberately no prefilled manifest in this change.
- Matching output SHA-256: skip the texture without downloading image tools.
- New, renamed or modified texture: process it again. Deleted paths are pruned.
- Changed optimizer script or pinned dependencies: process all textures again.
- Merge the automatic PR to persist the records on `main`. Until then, another
  main-branch push may repeat the pending work and update the same PR.

Runs are serialized and check out current `main`. An automatic PR merge produces
a main-branch run that recognizes the recorded outputs, preventing an endless
compression/PR loop. Record-only changes can also produce a PR.

The PR action stages generated changes with its default `git add -A`. There are
no per-extension Git globs: an absent optional format (for example, no APNG files)
would make `git add` reject the entire pathspec list. Tests use temporary Git
repositories, Python caches are ignored, and tools/reports stay outside the
checkout, leaving only optimized images and the manifest to commit.

## Compression and exactness

The job downloads the pinned Linux OxiPNG 10.2.1 binary and checks its SHA-256
before execution. Pinned Python wheels provide Google's ZopfliPNG through
`zopfli.png`, plus an independent PyPNG decoder for validation.

For each static PNG it compares the original against:

1. OxiPNG `-o max` with libdeflate.
2. OxiPNG `-o max --zopfli --zi 30 --fast` (upstream's recommended filter
   preselection mode for Zopfli).
3. ZopfliPNG with 30 iterations, using both the original and the best OxiPNG result
   as inputs when they differ. Sprites up to 4,096 pixels try all `01234mepb`
   filter strategies; larger images use ZopfliPNG's automatic filter preselection
   to keep the first full pass practical (exhaustive large-GUI trials can take
   several minutes per image for no extra reduction).

The smallest verified candidate wins; equal or larger candidates never replace
the original. No optimizer guarantees a global minimum for every image, so this
compares actual output sizes rather than declaring one tool universally best.
Two worker processes bound CPU usage and parallelize independent images; each
OxiPNG process uses one Rayon thread.

No quantization, `--alpha`, `--scale16`, `--lossy_transparent`, `--lossy_8bit`, or
metadata stripping is enabled. Every candidate must decode to **identical RGBA
samples at 16-bit precision**, including the hidden RGB values of fully
transparent pixels. All non-encoding metadata must match. APNGs use only OxiPNG;
the default image, every frame, frame controls and metadata are validated so that
animation cannot silently become a static PNG. Any failed compressor or validation
fails the job before the PR step.

If OxiPNG drops an sRGB chunk while converting a texture to grayscale, it is retried
with grayscale conversion disabled, preserving the original color metadata.

Pngyu/pngquant is unsuitable here because palette quantization is lossy:
<https://pngquant.org/>. Tool references:
<https://github.com/oxipng/oxipng>, <https://github.com/google/zopfli>,
<https://github.com/fonttools/py-zopfli>.

## Repository setup

In **Settings → Actions → General → Workflow permissions**, enable
**Allow GitHub Actions to create and approve pull requests**. The workflow requests
`contents: write` and `pull-requests: write` and uses the built-in `GITHUB_TOKEN`;
no personal token is required. Repository or organization policy must permit this.
It never automatically merges or approves the PR.

GitHub does not trigger other push/PR workflows for changes created using
`GITHUB_TOKEN`. If the generated PR needs required CI checks, use an appropriately
scoped GitHub App token/PAT in the checkout and PR steps, or manually run the
repository's dispatchable checks before merging. See the
[create-pull-request token documentation](https://github.com/peter-evans/create-pull-request#token).

## Local verification

With OxiPNG **10.2.1** on `PATH`:

```sh
python -m pip install -r scripts/textures/requirements.txt
python -m unittest discover -s scripts/textures -v
python scripts/textures/optimize.py --scan
python scripts/textures/optimize.py --report /tmp/texture-report.md
```

The last command modifies tracked images and the processing manifest. Tests use
temporary Git repositories and do not modify repository textures. `--scan` needs
only Python's standard library and Git. The Actions step summary and PR body show
processed counts and byte savings.
