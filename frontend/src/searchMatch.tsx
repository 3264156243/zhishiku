export function searchPattern(query: string, mode: string) {
  const words = mode === "exact" ? [query] : (query.match(/[\p{L}\p{N}]+/gu) ?? [query]);
  const terms = [...new Set(words)]
    .filter(Boolean)
    .sort((first, second) => second.length - first.length);
  if (!terms.length) return undefined;
  const escaped = terms.map((term) => term.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"));
  return new RegExp(`(${escaped.join("|")})`, "giu");
}

export function highlightText(text: string, query: string, mode: string) {
  const pattern = searchPattern(query, mode);
  if (!pattern) return text;
  const parts = text.split(pattern);
  if (parts.length === 1) return text;
  return parts
    .map((part, index) => index % 2 === 1 ? <mark key={index}>{part}</mark> : part);
}
