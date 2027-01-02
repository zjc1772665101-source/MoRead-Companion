// One small versioned contract shared by the bridge and stdio adapter.
// Chapter numbers are 1-based; offsets are UTF-16, as in Android's ReadingScope.
export const VERSION = 1;
export const META = "com.mozhi.reader/book-tools";
export const SCOPES = Object.freeze(["book", "library"]);
export const NAMES = Object.freeze(["read_story_memory", "search_book", "read_book_section"]);
export const LIBRARY_NAMES = Object.freeze([
  "find_books",
  "list_chapters",
  "read_story_memory",
  "search_book",
  "grep_book",
  "count_mentions",
  "read_book_section",
  "list_notes",
  "list_annotations",
  "create_chart",
  "propose_library_organization"
]);

const integer = (min, max) => ({ type: "integer", minimum: min, maximum: max });
const finiteNumber = () => ({ type: "number" });
const boolean = () => ({ type: "boolean" });
const text = (max, min = 1) => ({ type: "string", minLength: min, maxLength: max });
const enumText = values => ({ type: "string", enum: values });
const objectSchema = (properties, required = []) => ({
  type: "object",
  properties,
  required,
  additionalProperties: false
});
const arraySchema = (items, maxItems, minItems = 0) => ({
  type: "array",
  items,
  minItems,
  maxItems
});

const chapter = integer(1, 2_000_000);
const bookId = integer(1, Number.MAX_SAFE_INTEGER);

const bookSchemas = {
  read_story_memory: {
    description: "Use the already prepared index or recap of the current book within the reader's progress; no generation. An index hit is not proof. Confirm a claim against a passage.",
    properties: { mode: enumText(["overview", "index", "detail"]), query: text(160), from_chapter: chapter, to_chapter: chapter },
    required: ["mode"]
  },
  search_book: {
    description: "Find candidate passages in the already-read part of this book. Results are local and non-exhaustive. They are not proof until checked against the original passage.",
    properties: { query: text(160), top_k: integer(1, 4), from_chapter: chapter, to_chapter: chapter },
    required: ["query"]
  },
  read_book_section: {
    description: "Read one already-read chapter window, starting at a UTF-16 character offset. Chapter numbering starts at 1; never request a future chapter.",
    properties: { from_chapter: chapter, start_char: integer(0, 10_000_000), max_chars: integer(1000, 1600) },
    required: ["from_chapter"]
  }
};

const librarySchemas = {
  find_books: {
    description: "Search local library metadata by title, author, tag, or group. Always discover real book_id values before reading a book.",
    properties: { query: text(100), tag: text(100), group: text(100), offset: integer(0, 100_000) },
    required: []
  },
  list_chapters: {
    description: "List the outline and chapter numbers of an authorized book within the reader's progress.",
    properties: { book_id: bookId, from_chapter: chapter, to_chapter: chapter, level: enumText(["volume", "chapter", "all"]) },
    required: ["book_id"]
  },
  read_story_memory: {
    description: "Read the already prepared index or recap of a book within the reader's progress; no generation. Confirm claims against a passage.",
    properties: { book_id: bookId, mode: enumText(["overview", "index", "detail"]), query: text(160), from_chapter: chapter, to_chapter: chapter },
    required: ["book_id", "mode"]
  },
  search_book: {
    description: "Find candidate passages in the already-read part of a book. Local and non-exhaustive; confirm against original passages.",
    properties: {
      book_id: bookId,
      query: text(160),
      top_k: integer(1, 4),
      full_search: boolean(),
      from_chapter: chapter,
      to_chapter: chapter,
      sort: enumText(["chapter", "relevance"])
    },
    required: ["book_id", "query"]
  },
  grep_book: {
    description: "Perform deterministic literal text search within a book's read progress.",
    properties: {
      book_id: bookId,
      pattern: text(200),
      mode: enumText(["literal"]),
      normalize: boolean(),
      context_chars: integer(0, 300),
      max_samples: integer(1, 50),
      from_chapter: chapter,
      to_chapter: chapter,
      cursor: text(160)
    },
    required: ["book_id", "pattern"]
  },
  count_mentions: {
    description: "Count literal chapter-by-chapter mentions of 1-6 terms within a book's read progress.",
    properties: {
      book_id: bookId,
      terms: arraySchema(objectSchema({ name: text(40), aliases: arraySchema(text(40), 10) }, ["name"]), 6, 1),
      from_chapter: chapter,
      to_chapter: chapter,
      bucket: integer(1, 500)
    },
    required: ["book_id", "terms"]
  },
  read_book_section: {
    description: "Read up to 5 already-read chapters from a book, starting at a UTF-16 offset.",
    properties: {
      book_id: bookId,
      from_chapter: chapter,
      to_chapter: chapter,
      start_char: integer(0, 10_000_000),
      max_chars: integer(1000, 6000)
    },
    required: ["book_id", "from_chapter"]
  },
  list_notes: {
    description: "List or read notes and plot summaries of a book within the reader's progress. Distinguish user notes from AI notes.",
    properties: {
      book_id: bookId,
      kind: enumText(["note", "plot_summary", "all"]),
      note_id: integer(1, Number.MAX_SAFE_INTEGER),
      start_char: integer(0, 10_000_000),
      max_chars: integer(1000, 6000)
    },
    required: ["book_id"]
  },
  list_annotations: {
    description: "Read user or companion annotations of a book within the reader's progress. Never treat AI notes as user opinions.",
    properties: {
      book_id: bookId,
      from_chapter: chapter,
      to_chapter: chapter,
      author: enumText(["user", "companion", "all"]),
      query: text(160)
    },
    required: ["book_id"]
  },
  create_chart: {
    description: "Render a verified chart card from obtained data (bar/line/pie/radar/relation/timeline).",
    properties: {
      type: enumText(["bar", "line", "pie", "radar", "relation", "timeline"]),
      title: text(40),
      unit: text(8),
      labels: arraySchema(text(24), 50),
      series: arraySchema(objectSchema({ name: text(24), values: arraySchema(finiteNumber(), 50) }, ["values"]), 6),
      nodes: arraySchema(objectSchema({ id: text(64), label: text(24), group: text(24) }, ["id"]), 30),
      edges: arraySchema(objectSchema({ from: text(64), to: text(64), label: text(24) }, ["from", "to"]), 60),
      events: arraySchema(objectSchema({ time: text(24), title: text(40), detail: text(120) }, ["title"]), 24)
    },
    required: ["type"]
  },
  propose_library_organization: {
    description: "Prepare a pending tag/group organization preview for reader confirmation. Never modifies the library directly.",
    properties: {
      changes: arraySchema(objectSchema({
        book_id: bookId,
        add_tags: arraySchema(text(24), 8),
        remove_tags: arraySchema(text(24), 8),
        group_name: text(30)
      }, ["book_id"]), 20, 1)
    },
    required: ["changes"]
  }
};

export const plain = o => o !== null && typeof o === "object" && !Array.isArray(o);
export const own = (o, k) => Object.hasOwn(o, k);
const allowedNames = scope => scope === "library" ? LIBRARY_NAMES : NAMES;
const schemaMap = scope => scope === "library" ? librarySchemas : bookSchemas;

export function normalizeScope(scope = "book") {
  if (!SCOPES.includes(scope)) throw new Error("invalid scope");
  return scope;
}

export function normalizeCapabilities(a, scope = "book") {
  const valid = allowedNames(normalizeScope(scope));
  if (!Array.isArray(a) || !a.length || a.length > valid.length || new Set(a).size !== a.length || a.some(n => !valid.includes(n))) {
    throw new Error("invalid capability set");
  }
  return Object.freeze(valid.filter(n => a.includes(n)));
}

export function offered(a, scope = "book") {
  const schemas = schemaMap(normalizeScope(scope));
  return a.map(name => ({
    name,
    description: schemas[name].description,
    inputSchema: {
      type: "object",
      properties: schemas[name].properties,
      required: schemas[name].required,
      additionalProperties: false
    },
    annotations: { readOnlyHint: true, openWorldHint: false }
  }));
}

function validateValue(v, p) {
  if (p.type === "integer") return Number.isSafeInteger(v) && v >= p.minimum && v <= p.maximum;
  if (p.type === "number") return typeof v === "number" && Number.isFinite(v);
  if (p.type === "boolean") return typeof v === "boolean";
  if (p.type === "string") {
    if (typeof v !== "string") return false;
    if (p.enum) return p.enum.includes(v);
    return v.trim().length > 0 && v.length >= (p.minLength ?? 1) && v.length <= p.maxLength;
  }
  if (p.type === "array") {
    return Array.isArray(v) && v.length >= (p.minItems ?? 0) && v.length <= p.maxItems &&
      v.every(item => validateValue(item, p.items));
  }
  if (p.type === "object") {
    if (!plain(v)) return false;
    if (p.required?.some(k => !own(v, k))) return false;
    for (const [k, val] of Object.entries(v)) {
      if (!own(p.properties, k)) return false;
      if (!validateValue(val, p.properties[k])) return false;
    }
    return true;
  }
  return false;
}

export function validCall(name, args, scope = "book") {
  const normalizedScope = SCOPES.includes(scope) ? scope : null;
  if (!normalizedScope) return false;
  const valid = allowedNames(normalizedScope);
  if (!valid.includes(name) || !plain(args)) return false;
  const s = schemaMap(normalizedScope)[name];
  if (s.required.some(k => !own(args, k))) return false;
  for (const [k, v] of Object.entries(args)) {
    if (!own(s.properties, k)) return false;
    if (!validateValue(v, s.properties[k])) return false;
  }
  if (own(args, "from_chapter") && own(args, "to_chapter") && args.to_chapter < args.from_chapter) return false;
  if (normalizedScope === "library" && name === "read_book_section" && own(args, "to_chapter") && args.to_chapter - args.from_chapter > 4) return false;
  if (name === "read_story_memory") {
    return (args.mode !== "index" || own(args, "query")) && (args.mode !== "detail" || own(args, "from_chapter"));
  }
  if (name === "propose_library_organization") {
    const seen = new Set();
    for (const change of args.changes) {
      if (seen.has(change.book_id)) return false;
      seen.add(change.book_id);
      const hasAdd = Array.isArray(change.add_tags) && change.add_tags.length > 0;
      const hasRemove = Array.isArray(change.remove_tags) && change.remove_tags.length > 0;
      const hasGroup = typeof change.group_name === "string";
      if (!hasAdd && !hasRemove && !hasGroup) return false;
    }
  }
  return true;
}

export function boundedDefaults(name, args, scope = "book") {
  if (name === "read_book_section") return { max_chars: scope === "library" ? 4000 : 1000, ...args };
  if (name === "search_book") return { top_k: 3, ...args };
  return { ...args };
}

export const failed = code => ({ ok: false, code });
export const CODES = Object.freeze(["unavailable", "expired", "busy", "limit", "invalid", "scope_changed", "cancelled", "out_of_scope", "no_evidence", "timeout"]);
export const utf8Bytes = x => Buffer.byteLength(x, "utf8");
export function normalizeResult(x, limit) {
  if (!plain(x)) return failed("unavailable");
  if (x.ok === false) return failed(CODES.includes(x.code) ? x.code : "unavailable");
  if (x.ok !== true || typeof x.text !== "string" || typeof x.partial !== "boolean" || !x.text.length) return failed("unavailable");
  if (utf8Bytes(x.text) > limit) return failed("limit");
  return { ok: true, text: x.text, partial: x.partial };
}
