# Design log

Iterations on the workspace's visual identity, each one committed with a green
build. The evidence lives in `docs/screenshots/` and `frontend/app/globals.css`.

## Direction

An engineering-drawing identity: the product is a systems-design lab, so the
page reads like the graph paper its users think on. Faint blueprint grid on
warm paper, ink text, one petrol accent for structure and actions, and a single
warm signal reserved for attention. Dense, legible, tabular.

## Passes

| Pass | Commit | Scope |
| --- | --- | --- |
| 1 | `707156b` | Palette, grid background, header, panels, tables, badges |
| 2 | `2166fc4` | Sign-in card (the front door), notices, empty/error states |
| 3 | `2953c7f` | Reading surfaces: problem brief typography, run timeline, findings |
| 4 | `72c8149` | Phone widths: wrapping header nav, stacked filters, tighter tables |

## Captures

Signed-in desktop: home, problems, leaderboard, problem detail, sign-in.
Signed-in mobile (scripted Chrome over CDP, session set as the app does it):
`mobile-problems-signedin.png`, `mobile-problem-signedin.png`.

The earlier `mobile-home.png`, `mobile-problems.png` and `mobile-problem.png`
are byte-identical images of the signed-out sign-in gate and are not evidence of
those pages.

## Measured layout check

Scripted Chrome at an emulated mobile viewport, signed in, evaluating
`documentElement.scrollWidth` against `innerWidth` on `/problems`,
`/problems/url-shortener`, `/leaderboard` and `/profile`:

```
{"path":"/problems","width":487,"scrollWidth":487,"overflow":false,"offenders":[]}
{"path":"/problems/url-shortener","width":487,"scrollWidth":487,"overflow":false,"offenders":[]}
{"path":"/leaderboard","width":487,"scrollWidth":487,"overflow":false,"offenders":[]}
{"path":"/profile","width":487,"scrollWidth":487,"overflow":false,"offenders":[]}
```

No horizontal overflow and no element extending past the viewport on any of the
four pages. Caveat: Chrome laid the page out at 487 CSS px (not the requested
390), so this proves there is no overflow at 487; the exact 390 layout still
needs a capture whose emulated width is honoured.

## The 487 px finding

With navigation settled and `--force-device-scale-factor=1`, the signed-in pages
still lay out at **487 CSS px** when 390 is requested:

```
/problems             width 487  overflow false
/problems/url-shortener width 487  overflow false
/leaderboard          width 487  overflow false
/profile              width 487  overflow false
```

That is not "no overflow": Chrome expanded the layout viewport because something
on these pages has a ~487 px minimum width, so a real 390 px phone would zoom out
to show it. The home page, by contrast, laid out at a true 390. This is the actual
mobile defect to fix next, and the earlier `overflow:false` readings were
misleading for exactly this reason.

## Remaining

- A capture that actually lays out at 390 px, then a fifth pass if it shows
  crowding.
- A human or vision-capable review of the screenshots; this session could
  capture and measure them but not critique them visually.
