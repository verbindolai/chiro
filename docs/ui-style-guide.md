# UI style guide

How chiro's web app looks, and which element is used when. It applies to every page in `web/`. The
shared pieces are in `web/src/ui.tsx` and `web/src/styles/`, one file per part of the app in the
order `web/src/index.css` lists: use them, do not write a variant for one page. A pattern this guide
does not have is added here in the same pull request.

## Order on a page

1. Breadcrumb, only on a page inside another one (a folder, a document).
2. `PageHeader`: the title, the "Learn more" link beside it (`docs`), and one sentence below only if
   the title does not say what the page is for (`description`). The page's actions stand at the right,
   the primary one last.
3. Notices about the whole page.
4. Tabs, if the page has views.
5. The content: a list, or sections.

Lists and dashboards use the whole width. Forms and settings use `FormPage`, a column of 880 px under
the title. A paragraph is never wider than 52rem.

## Lines

Space groups things first. A line is only for a border between two neighbours of the same kind:

| Line | Where | Colour |
|---|---|---|
| Section line | between two sections of a page (`.panel`) or of a side surface | `--line-strong` |
| Row line | between two rows of one list, and under a table's column heads | `--line` |
| Edge | the sidebar, the tab bar, tabs, a bar that sticks while the page scrolls | `--line` |

So there is no line:

- under a page header, or under a section's heading
- above the first or below the last row of a list
- between a notice or a surface and the section after it: their own edge is enough
- between label and value pairs (`.facts`)

`.panel` and `.row` draw their lines themselves. Do not add a `border-top` for one page.

## Sections, rows, surfaces

| Element | For | Looks |
|---|---|---|
| Section, `section.panel` with an `h2` | a part of a page | space and the section line, no box |
| List, `DocRow`, `.row` or `table.list` | several things of one kind | rows with the row line, 0.5rem in from the edge, no box |
| Facts, `dl.facts` | properties of one thing | label muted at the left, value at the right, no lines |
| Surface, `.surface` | what is set apart: an open form, details beside a document, a card with a state and actions of its own | a tinted plane without border or shadow, never inside another surface |
| Notice, `Notice` | a state the owner should know about | a tinted plane; `warn` and `error` only when something is wrong or missing. What an action came to ("Saved.", an error after a button) has a close button (`onClose`). What still holds has none: a state that needs an answer, or a page that did not load, which has **Try again** |
| Hint, `PushHint` | something useful the owner has not turned on (pushes on this device), on the Overview alone | a surface with one sentence, the button that does it, and **Not now**, which hides it on this device for good. One hint at a time |
| State, `StateHead` | how the thing a page is about stands, first on the page (encryption is on, nothing is damaged) | a surface with a shape in the state's colour, the state, one muted line, and the one action that fixes it |
| Row that opens, `FoldRow` in `ul.fold-list` | things with more facts than a row shows (mirrors, devices) | a row with an icon, what matters, and an arrow for the details; what needs an answer stands under the row, open or not |
| Row that is edited, `EditRow` on the Policies page | things that are read often and changed seldom (tiers, rules, settings) | one line in words that says how it is set, and **Edit**, which opens its fields under it; a "changed" flag until it is saved. Nobody meets a page of open fields |
| Ordered row, `.rule-row` on the Filing page | things whose order decides (filing rules) | a number, the name with its conditions in words under it, what it does, **Edit**, which opens a dialog, and a "⋯" menu that moves or deletes it |
| Counts, `.results-table` on the Filing page | how often something was right | a table with "11 of 12" at the right of each cell, never a percentage alone: the numbers are small. No chart |
| Offer, `.rule-offer` in the inbox | a lasting choice that follows from what the owner just did (a rule from a changed folder) | a surface under the field with one question and its button; gone once it is made |
| Finding, `FoldRow` on the Doctor page | something chiro asks or warns about | one plain sentence that names the document, a muted line with what it means, the button that settles it; paths and exact messages only in the details. More than three of a kind are one row |
| Fold, `details` | what few need: technical details, a file as text | a triangle and a muted label |
| Photographed pages, `ScanDialog` | paper on its way to the inbox | a dialog with the pages as pictures, icon buttons under each, and the way forward below. Closing it keeps the pages; only **Discard…** drops them |
| Empty state, `Empty` | a list without entries | an icon, one sentence, and the action that fills it |

A section's own action ("Change", "Check again") is a ghost button at the right of its heading
(`.section-head`). A row's actions are ghost buttons at the row's right end. More than two go into a
"⋯" menu.

A list of things whose properties are compared (AI providers) is a table with column heads, not a
sentence per row. What is retired or done is not in the list: a muted count at the right of the
section's heading shows it. A page that is one list without a section heading (clients) has it in a
fold under the list. What is off but can be turned on again stays in the list, paler.

A list beside a form (the inbox) has one line above it: its views as tabs with their counts, and the
other filters behind a filter icon. A filter that is on is named under that line. An entry has two
lines: what it is, and the one thing to know next. An action for a view stands in that view only.

Several requests with one answer (approvals, in the chat and on their page) are one surface with a ticked
row each (`ApprovalDocs`); its buttons say how many they answer for. What comes in while the owner looks at
it is marked "New" and not ticked, and new surfaces go below: nothing is approved that was not seen. An
action that covers more than the ticks (an hour) stands apart, below the buttons, and says so.

A permission that runs out by itself (a client's hour) is a row above the requests: who, until when, and
a ghost button that ends it now. Ending it takes no dialog, since it only takes something away.

## Chat

- The conversation is a centred column of 760 px. A new one starts in the middle of the page: a
  question, the field, and the last conversations.
- The field is one box: the text, and under it attaching, who answers, and Send as a round icon button.
- Its head is one line: back, the title, and icon buttons. It has no `PageHeader`.
- What waits for the owner's answer stands below the lines of the step that asked.

## Start pages

What stands alone before the app (loading, no connection, the locked offline documents) is a
`StartPage`: one centred column that fits the window without scrolling.

- The wordmark is the `h1` and stands at the same height on each, so one page follows the other without
  a jump. The `h2` below it is the page's title, in `--fs-title`.
- The way forward is one button as wide as the column. Other ways out stand at the foot.
- Waiting is a thin moving line (`Waiting`). Its text comes after a second, so a quick start shows none.
  `index.html` holds the same page as plain HTML, for the time before the app runs: change both.

## Type

Three sizes and two weights. Rank comes from weight, colour and space.

| Token | Size | For |
|---|---|---|
| `--fs-title` | 22 px, 600 | the page's title (`h1`), one per page |
| `--fs-body` | 15 px | text and fields; with 600 for headings (`h2`, `h3`) and names |
| `--fs-small` | 13 px | field labels, column heads, times and other notes beside something |

- Headings follow the outline: `h1` page, `h2` section, `h3` part of a section. No level is skipped.
- Muted (`--muted`) is for what can be skipped when reading. Text is never smaller than 13 px.
- Monospace is for what is typed or read by a machine: paths, commands, variables, folder numbers.
- Sentence case everywhere, no upper-case labels. A heading has no full stop and does not repeat the
  page's title.

## Space

| Between | Space |
|---|---|
| page header and content | 1.5rem |
| two sections | 2rem above the line, 1.5rem below it |
| a section's heading and its content | 0.6rem |
| rows | 0.45rem padding for one line, 0.75rem for more |

What belongs together stands closer than what does not.

## Colour

- The accent is for the current place, links, the primary button and counts that wait. A fold is not
  a link, so it is muted.
- Green, amber and red belong to tiers and states, always with a shape or a word beside them.
- An area's colour is only its small square.

## Forms

- One field per row: the label stands at the left of its field (`.setting-field`, the inbox's
  `.file-form`).
- Several fields in a row, as in a document's edit form: every label of the form stands above its
  field (`.form-grid`).
- On a phone every label stands above.
- Every field has a `<label>` linked to it. A placeholder is an example, not a label. Only a field in
  a table, whose column head names it, or a search has an `aria-label` instead.

## Buttons

| Kind | For |
|---|---|
| Primary | the way forward, one per view |
| Secondary (the default) | every other action |
| Ghost | an action in a row, a card or a section's heading; icon buttons |
| Danger | the confirming button of a dialog in which something is lost |
| Link | going somewhere, never changing something |

- The way forward is the rightmost button, Cancel or Back stands left of it (`ActionBar`).
- A deletion is confirmed in a dialog (`ConfirmButton`).
- A dialog with fields (`ConfirmDialog` with `form`) closes with Cancel or Escape, not with a press beside it.
- A label is a verb that says what happens. "…" means that a question or a step follows.

## Texts

A page says what is there, what can be chosen and what cannot be undone. Explanations belong in the
documentation, behind "Learn more" (`web/src/docs.ts`).

## Navigation

On a desktop the button beside the wordmark collapses the sidebar to its icons, and this browser
remembers it. Each icon then has its name as a tooltip, and the counts stay. With the chat beside the page
in a window under 1500 px the sidebar is always collapsed, without the button. The phone's drawer never is.

The sidebar's foot shows which chiro runs: its version, for a build that is no release also its commit.
It leads to the Server page. A name the owner gave the vault stands under the wordmark, on a phone beside
it, and first in the browser's tab. The icon button beside it reloads chiro, for the installed app, which has
no browser bar; it asks first if inbox changes or a chat message would be lost. The passkey of this browser is on the Passkeys page.

## Phones (up to 760 px)

- Controls are at least 44 px high, small buttons and chips 36 px. Field text is 16 px, so that iOS
  does not zoom in.
- A table of class `phone-cards` turns into one block per row. Dialogs open from the bottom.

## Before a pull request

Look at the page in light and dark, at 1440 px and at 390 px, empty and with content.

## Where the rules come from

- Space before lines: Nielsen Norman Group on
  [proximity](https://www.nngroup.com/articles/gestalt-proximity/) and
  [common region](https://www.nngroup.com/articles/common-region/).
- Different lines for sections and for related rows: [Material](https://m1.material.io/components/dividers.html)
  and [eBay Playbook](https://playbook.ebay.com/design-system/components/divider).
- One header with title, description and actions:
  [Primer](https://primer.style/product/components/page-header/guidelines).
- Few type styles, rank by weight: [Carbon](https://carbondesignsystem.com/elements/typography/style-strategies/).
