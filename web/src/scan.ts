/**
 * Paper photographed page by page, as one PDF: what is done to each photo (turned, cut to its four
 * corners and pulled straight), and the PDF around the pictures. All of it runs in the browser; the
 * server gets the finished file and runs OCR on it as on any scan.
 */

/** A point on a picture, from 0 to 1 of its width and height. */
export type Point = { x: number; y: number }
/** The corners of the paper: top left, top right, bottom right, bottom left. */
export type Corners = readonly [Point, Point, Point, Point]

export type ScanPage = {
  id: number
  /** The photo as the camera gave it. */
  photo: File
  /** Quarter turns to the right. */
  turns: number
  /** Where the paper lies on the photo, before it is turned; null for the whole photo. */
  corners: Corners | null
}

/** A4 at 300 dpi on its long side: more than OCR needs, and a page stays near one megabyte. */
const LONG_SIDE = 3508
/** The photo a page is cut from may be larger, but not beyond the 16 megapixels an iPhone's canvas takes. */
const SOURCE_SIDE = 4096
const QUALITY = 0.85
/** The long side of A4 in points. */
const A4 = 842

// Pages not yet added stay while the owner looks at another page of the app; closing it drops them.
let kept: readonly ScanPage[] = []
export const keptPages = () => kept
export function keepPages(pages: readonly ScanPage[]) {
  kept = pages
}

/** [p] after [turns] quarter turns to the right of the picture it is on. */
export function turnPoint(p: Point, turns: number): Point {
  switch (((turns % 4) + 4) % 4) {
    case 1:
      return { x: 1 - p.y, y: p.x }
    case 2:
      return { x: 1 - p.x, y: 1 - p.y }
    case 3:
      return { x: p.y, y: 1 - p.x }
    default:
      return p
  }
}

/** [corners] on the turned picture, again beginning at its top left. */
export function turnCorners(corners: Corners, turns: number): Corners {
  const n = ((turns % 4) + 4) % 4
  const at = (i: number) => turnPoint(corners[(i - n + 4) % 4]!, n)
  return [at(0), at(1), at(2), at(3)]
}

/** Whether [corners] go round a shape without a dent or a crossing, which is all that can be pulled straight. */
export function usable(corners: Corners): boolean {
  return corners.every((p, i) => {
    const q = corners[(i + 1) % 4]!
    const r = corners[(i + 2) % 4]!
    return (q.x - p.x) * (r.y - q.y) - (q.y - p.y) * (r.x - q.x) > 0.001
  })
}

/** The size of the straight page cut from [corners] (in pixels): its longer edges, at most [max]. */
export function straightSize(corners: Corners, max = LONG_SIDE): { width: number; height: number } {
  const [a, b, c, d] = corners
  const length = (p: Point, q: Point) => Math.hypot(p.x - q.x, p.y - q.y)
  const width = Math.max(length(a, b), length(d, c))
  const height = Math.max(length(a, d), length(b, c))
  const scale = Math.min(1, max / Math.max(width, height))
  return { width: Math.max(1, Math.round(width * scale)), height: Math.max(1, Math.round(height * scale)) }
}

/** The perspective that takes the unit square to [corners]: where a point of the straight page lies on the photo. */
export function perspective([a, b, c, d]: Corners): (u: number, v: number) => Point {
  const sx = a.x - b.x + c.x - d.x
  const sy = a.y - b.y + c.y - d.y
  const dx1 = b.x - c.x
  const dx2 = d.x - c.x
  const dy1 = b.y - c.y
  const dy2 = d.y - c.y
  const det = dx1 * dy2 - dx2 * dy1
  const g = (sx * dy2 - dx2 * sy) / det
  const h = (dx1 * sy - sx * dy1) / det
  return (u, v) => {
    const w = g * u + h * v + 1
    return {
      x: ((b.x - a.x + g * b.x) * u + (d.x - a.x + h * d.x) * v + a.x) / w,
      y: ((b.y - a.y + g * b.y) * u + (d.y - a.y + h * d.y) * v + a.y) / w,
    }
  }
}

type Pixels = { data: Uint8ClampedArray; width: number; height: number }

/** Fills [to] with what [from] shows inside [corners] (in its pixels), pulled straight. */
export function straighten(from: Pixels, corners: Corners, to: Pixels) {
  const source = perspective(corners)
  for (let y = 0, o = 0; y < to.height; y++) {
    for (let x = 0; x < to.width; x++, o += 4) {
      const p = source((x + 0.5) / to.width, (y + 0.5) / to.height)
      const px = Math.min(from.width - 1, Math.max(0, p.x - 0.5))
      const py = Math.min(from.height - 1, Math.max(0, p.y - 0.5))
      const x0 = Math.floor(px)
      const y0 = Math.floor(py)
      const fx = px - x0
      const fy = py - y0
      const i = (y0 * from.width + x0) * 4
      const right = x0 + 1 < from.width ? 4 : 0
      const below = y0 + 1 < from.height ? from.width * 4 : 0
      for (let k = 0; k < 3; k++) {
        const top = from.data[i + k]! * (1 - fx) + from.data[i + right + k]! * fx
        const bottom = from.data[i + below + k]! * (1 - fx) + from.data[i + below + right + k]! * fx
        to.data[o + k] = top * (1 - fy) + bottom * fy
      }
      to.data[o + 3] = 255
    }
  }
}

function canvas(width: number, height: number): [HTMLCanvasElement, CanvasRenderingContext2D] {
  const element = document.createElement('canvas')
  element.width = width
  element.height = height
  const context = element.getContext('2d')
  if (!context) throw new Error('This browser cannot edit photos.')
  return [element, context]
}

/** [page] as it goes into the PDF, or a smaller picture of it of at most [max] pixels. */
export async function drawPage(page: ScanPage, max = LONG_SIDE): Promise<HTMLCanvasElement> {
  let bitmap: ImageBitmap
  try {
    bitmap = await createImageBitmap(page.photo)
  } catch {
    throw new Error('This browser cannot read the photo.')
  }
  const side = page.corners ? Math.min(SOURCE_SIDE, max * 2) : max
  const scale = Math.min(1, side / Math.max(bitmap.width, bitmap.height))
  const [photo, on] = canvas(Math.round(bitmap.width * scale), Math.round(bitmap.height * scale))
  on.imageSmoothingQuality = 'high'
  on.drawImage(bitmap, 0, 0, photo.width, photo.height)
  bitmap.close()
  let flat = photo
  if (page.corners) {
    const corners = page.corners.map((p) => ({ x: p.x * photo.width, y: p.y * photo.height })) as unknown as Corners
    const { width, height } = straightSize(corners, max)
    const [cut, context] = canvas(width, height)
    const straight = context.createImageData(width, height)
    straighten(on.getImageData(0, 0, photo.width, photo.height), corners, straight)
    context.putImageData(straight, 0, 0)
    // Phones give a page few of these: its memory goes back now, not with the next collection.
    photo.width = 0
    flat = cut
  }
  if (page.turns % 4 === 0) return flat
  const sideways = page.turns % 2 === 1
  const [turned, context] = canvas(sideways ? flat.height : flat.width, sideways ? flat.width : flat.height)
  context.translate(turned.width / 2, turned.height / 2)
  context.rotate((page.turns * Math.PI) / 2)
  context.drawImage(flat, -flat.width / 2, -flat.height / 2)
  flat.width = 0
  return turned
}

export function jpeg(picture: HTMLCanvasElement): Promise<Blob> {
  return new Promise((resolve, reject) =>
    picture.toBlob((blob) => (blob ? resolve(blob) : reject(new Error('The photo could not be saved.'))), 'image/jpeg', QUALITY),
  )
}

export type Picture = { jpeg: Uint8Array; width: number; height: number }

/** A PDF with one page for each of [pictures], as long as A4 on its long side. */
export function pdfOf(pictures: readonly Picture[]): Blob {
  const text = new TextEncoder()
  const parts: Uint8Array<ArrayBuffer>[] = []
  const offsets: number[] = []
  let length = 0
  const write = (part: string | Uint8Array) => {
    const bytes = typeof part === 'string' ? text.encode(part) : new Uint8Array(part)
    parts.push(bytes)
    length += bytes.length
  }
  const object = (id: number, dictionary: string, stream?: Uint8Array) => {
    offsets[id] = length
    write(`${id} 0 obj\n${dictionary}\n`)
    if (stream) {
      write('stream\n')
      write(stream)
      write('\nendstream\n')
    }
    write('endobj\n')
  }
  write('%PDF-1.4\n%\u00e2\u00e3\n')
  object(1, '<< /Type /Catalog /Pages 2 0 R >>')
  object(2, `<< /Type /Pages /Count ${pictures.length} /Kids [${pictures.map((_, i) => `${3 + i * 3} 0 R`).join(' ')}] >>`)
  pictures.forEach((p, i) => {
    const id = 3 + i * 3
    const scale = A4 / Math.max(p.width, p.height)
    const width = (p.width * scale).toFixed(2)
    const height = (p.height * scale).toFixed(2)
    const content = text.encode(`q ${width} 0 0 ${height} 0 0 cm /Page Do Q`)
    object(
      id,
      `<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${width} ${height}] /Contents ${id + 1} 0 R /Resources << /XObject << /Page ${id + 2} 0 R >> >> >>`,
    )
    object(id + 1, `<< /Length ${content.length} >>`, content)
    object(
      id + 2,
      `<< /Type /XObject /Subtype /Image /Width ${p.width} /Height ${p.height} /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${p.jpeg.length} >>`,
      p.jpeg,
    )
  })
  const table = length
  write(`xref\n0 ${offsets.length}\n0000000000 65535 f \n`)
  for (const offset of offsets.slice(1)) write(`${String(offset).padStart(10, '0')} 00000 n \n`)
  write(`trailer\n<< /Size ${offsets.length} /Root 1 0 R >>\nstartxref\n${table}\n%%EOF\n`)
  return new Blob(parts, { type: 'application/pdf' })
}

/** The file for the inbox: a single photo nobody changed as it is, everything else as one PDF. */
export async function scanFile(pages: readonly ScanPage[], now = new Date()): Promise<{ name: string; content: Blob }> {
  const [first] = pages
  if (pages.length === 1 && first && !first.corners && first.turns % 4 === 0) {
    return { name: first.photo.name || 'photo.jpg', content: first.photo }
  }
  const pictures: Picture[] = []
  // One after the other: a phone has no memory for several photos at full size.
  for (const [i, page] of pages.entries()) {
    try {
      const drawn = await drawPage(page)
      const { width, height } = drawn
      const blob = await jpeg(drawn)
      drawn.width = 0
      pictures.push({ jpeg: new Uint8Array(await blob.arrayBuffer()), width, height })
    } catch (e) {
      throw new Error(`Page ${i + 1}: ${e instanceof Error ? e.message : String(e)}`)
    }
  }
  return { name: `${scanName(now)}.pdf`, content: pdfOf(pictures) }
}

/** `Scan 2026-01-31 184502`: not first a date, which chiro would take for the letter's own. */
export function scanName(now: Date): string {
  const two = (n: number) => String(n).padStart(2, '0')
  const day = `${now.getFullYear()}-${two(now.getMonth() + 1)}-${two(now.getDate())}`
  return `Scan ${day} ${two(now.getHours())}${two(now.getMinutes())}${two(now.getSeconds())}`
}
