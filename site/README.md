# The Delos site

Plain HTML, CSS and JavaScript, without a build. `.github/workflows/pages.yml` publishes it when a change reaches `main`.

- `*.html`: one page each. The text is written there by hand.
- `js`: the figures (`*-figure.js`), the rules that they show, and the scripts that let a reader use them.
- `tools/figures.mjs`: writes the figures into the pages, between `<!--figure NAME-->` and `<!--/figure-->`, so that they show
  without scripts. Run it after a change to a figure. The workflow fails if a page is out of date.
- `fonts`: Alegreya Sans and Commit Mono, under the SIL Open Font License.
- `check`: the example programs of the pages, and programs that compare the rules in `js` with the Java code. They are run by
  hand, and the comment at the top of each says how.

```bash
cd site
node tools/figures.mjs
python3 -m http.server 8000    # then open http://localhost:8000
```

Links to the source name a commit, so that their line numbers stay right.
