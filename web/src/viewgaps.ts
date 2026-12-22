/** What the screen shows of the page, as `window.visualViewport` gives it. */
type View = { offsetLeft: number; offsetTop: number; width: number; height: number; scale: number }

/** A scrollbar takes this much at most: no reason to move a dialog. */
const SCROLLBAR = 20

/**
 * How far the visible part lies inside the page area of [width] by [height], on each side. None while
 * the owner has zoomed in: they look at a part of the dialog, which must not shrink to fit it.
 */
export function viewGaps(view: View, width: number, height: number) {
  if (view.scale > 1.01) return { top: 0, right: 0, bottom: 0, left: 0 }
  const gap = (n: number) => Math.max(0, Math.round(n))
  const right = gap(width - view.offsetLeft - view.width)
  const bottom = gap(height - view.offsetTop - view.height)
  return {
    top: gap(view.offsetTop),
    right: right <= SCROLLBAR ? 0 : right,
    bottom: bottom <= SCROLLBAR ? 0 : bottom,
    left: gap(view.offsetLeft),
  }
}
