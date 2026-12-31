// One small versioned contract shared by the bridge and stdio adapter.
// Chapter numbers are 1-based; offsets are UTF-16, as in Android's ReadingScope.
export const VERSION = 1;
export const META = "com.mozhi.reader/book-tools";
export const NAMES = Object.freeze(["read_story_memory","search_book","read_book_section"]);
const integer = (min,max) => ({type:"integer",minimum:min,maximum:max});
const text = max => ({type:"string",minLength:1,maxLength:max});
const chapter = integer(1,2_000_000);
const schemas = {
  read_story_memory:{description:"Use the already prepared index or recap of the current book within the reader's progress; no generation. An index hit is not proof. Confirm a claim against a passage.",properties:{mode:{type:"string",enum:["overview","index","detail"]},query:text(160),from_chapter:chapter,to_chapter:chapter},required:["mode"]},
  search_book:{description:"Find candidate passages in the already-read part of this book. Results are local and non-exhaustive. They are not proof until checked against the original passage.",properties:{query:text(160),top_k:integer(1,4),from_chapter:chapter,to_chapter:chapter},required:["query"]},
  read_book_section:{description:"Read one already-read chapter window, starting at a UTF-16 character offset. Chapter numbering starts at 1; never request a future chapter.",properties:{from_chapter:chapter,start_char:integer(0,10_000_000),max_chars:integer(1000,1600)},required:["from_chapter"]}
};
export const plain = o => o !== null && typeof o === "object" && !Array.isArray(o);
export const own=(o,k)=>Object.hasOwn(o,k);
export function normalizeCapabilities(a) {
  if (!Array.isArray(a) || !a.length || a.length>NAMES.length || new Set(a).size!==a.length || a.some(n=>!NAMES.includes(n))) throw new Error("invalid capability set");
  return Object.freeze(NAMES.filter(n=>a.includes(n)));
}
export function offered(a) {
  return a.map(name=>({name,description:schemas[name].description,inputSchema:{type:"object",properties:schemas[name].properties,required:schemas[name].required,additionalProperties:false},annotations:{readOnlyHint:true,openWorldHint:false}}));
}
export function validCall(name,args) {
  if(!NAMES.includes(name) || !plain(args)) return false;
  const s=schemas[name];
  if(s.required.some(k=>!own(args,k))) return false;
  for(const [k,v] of Object.entries(args)) {
    if (!own(s.properties,k)) return false;
    const p=s.properties[k];
    if(p.type==="integer" && (!Number.isSafeInteger(v)||v<p.minimum||v>p.maximum)) return false;
    if(p.type==="string" && (typeof v!=="string" || (p.enum?!p.enum.includes(v):(!v.trim() || v.length>p.maxLength)))) return false;
  }
  if(args.from_chapter && args.to_chapter && args.to_chapter<args.from_chapter) return false;
  return name!=="read_story_memory" || ((args.mode!=="index" || own(args,"query")) && (args.mode!=="detail" || own(args,"from_chapter")));
}
export function boundedDefaults(name,args) {
  return name==="read_book_section" ? {max_chars:1000,...args} : name==="search_book" ? {top_k:3,...args} : {...args};
}
export const failed = code => ({ok:false,code});
export const CODES = Object.freeze(["unavailable","expired","busy","limit","invalid","scope_changed","cancelled","out_of_scope","no_evidence","timeout"]);
export const utf8Bytes = x=>Buffer.byteLength(x,"utf8");
export function normalizeResult(x,limit) {
  if(!plain(x)) return failed("unavailable");
  if(x.ok===false) return failed(CODES.includes(x.code)?x.code:"unavailable");
  if(x.ok!==true || typeof x.text!=="string" || typeof x.partial!=="boolean" || !x.text.length) return failed("unavailable");
  if(utf8Bytes(x.text)>limit) return failed("limit");
  return {ok:true,text:x.text,partial:x.partial};
}
