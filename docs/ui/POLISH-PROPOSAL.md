# Portal polish: proposal (not started)

Status: proposal for the owner to accept, change or drop. Nothing here is implemented yet. It builds on
[REDESIGN-BRIEF.md](REDESIGN-BRIEF.md): the three themes, the layout and the accessibility rules stay as they are.

**Goal:** make the Default theme feel calm and precise, the way Apple's own apps do: fewer sizes, more space, quieter
surfaces, consistent motion. This is a refinement of what exists, not a fourth theme and not a new layout.

## Where the portal is today (measured on main, afca280)

| Measure | Today | Target |
| --- | --- | --- |
| Distinct font sizes in CSS | 65 (most common: 0.8, 0.86, 0.82, 0.78, 0.88, 0.84rem) | 7, as tokens |
| Hard-coded colours outside `tokens.css` | 173 | 0 outside tokens (charts excepted) |
| Distinct border radii | 11 | 3 (`--radius-sm/--radius/--radius-lg`, already defined) |
| Inline `style={{…}}` in JSX | 77 | under 20 (layout one-offs only) |
| Largest page component | `ProjectDetail.jsx`, 598 lines | unchanged: split only where a section is reused |

Sizes like 0.82rem next to 0.84rem are too close to see but make the pages feel slightly uneven. Fixing that is
most of the "polish".

## Proposed changes

1. **Type scale.** Seven tokens, used everywhere: caption 12px, footnote 13px, body 15px, callout 16px,
   headline 17px semibold, title 22px, large title 30px (page heads). Display numbers keep `--font-mono` in Dark.
2. **Spacing.** One 4px grid: `--s1` 4 … `--s8` 48. Cards get 20px padding, sections 32px gap.
3. **Surfaces.** In Default: cards borderless on a slightly grey page, one soft shadow, no nested borders;
   grouped "inset list" style for settings pages (Account, Connectors, Delivery settings), like iOS Settings.
4. **Chrome.** The top bar is already translucent (`--chrome` + `backdrop-filter`); keep it, add a hairline under
   it only after scrolling.
5. **Controls.** Segmented controls for 2–4 options (environment pickers, theme), switches for on/off settings,
   one primary button per view.
6. **Motion.** One duration pair (150ms for hovers and presses, 250ms for panels) on the existing `--spring`;
   nothing moves under `prefers-reduced-motion`.
7. **Icons.** One stroke width and size per context in `Icon.jsx` (16 inline, 20 in nav).
8. **Copy.** Sentence-case titles and buttons, plain status words ("Deployed", "Needs approval").

## Plan: small PRs, each with 1280px and 390px screenshots in all three themes

| PR | Contents | Risk |
| --- | --- | --- |
| 1 | Add type and spacing tokens; map existing sizes to the nearest token (mechanical) | low: visual nudges of ±1px |
| 2 | Replace the 173 colour literals with tokens; add any missing token | low |
| 3 | Radii and shadows to the three tokens; remove nested borders | low |
| 4 | Overview + sign-in page: large titles, inset groups, segmented env picker | medium: review screenshots |
| 5 | Account, Connectors, Delivery settings as inset lists; switches | medium |
| 6 | Motion and icon pass; inline styles moved into CSS | low |

Each PR keeps `npm run build` and the frontend tests green and changes no behaviour or access rule.

## Decisions for the owner

- Accept the seven-size scale, or keep Bright/Dark on their own sizes?
- Is the 15px body size right (today most text is about 13–14px)? Larger is calmer but shows fewer rows.
- Should Bright keep its hard black borders untouched by this pass (recommended), with only tokens 1–3 applied?
