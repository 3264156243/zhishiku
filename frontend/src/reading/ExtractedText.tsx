import { Fragment } from "react";
import type { ReactNode } from "react";

export interface TextSegment {
  text: string;
  label?: string;
  page?: number;
  sheet?: string;
  cell?: string;
  confidence?: number;
}

export function parseTextSegments(value?: string): (TextSegment | null)[] {
  try {
    const parsed = JSON.parse(value ?? "[]");
    // Preserve the stored indexes used by document citations.
    return Array.isArray(parsed)
      ? parsed.map(item => typeof item?.text === "string" ? item as TextSegment : null)
      : [];
  } catch {
    return [];
  }
}

function textParts(segments: (TextSegment | null)[]) {
  let previous: TextSegment | undefined;
  return segments.flatMap((segment, index) => {
    if (!segment) return [];
    const separator = !previous ? "" : previous.page !== segment.page || previous.sheet !== segment.sheet ? "\n\n" : "\n";
    previous = segment;
    return [{ segment, index, separator }];
  });
}

export function extractedTextLayout(segments: (TextSegment | null)[], body: string) {
  const parts = textParts(segments);
  const offsets = new Map<number, number>();
  let length = 0;
  const text = parts.map(({ segment, index, separator }) => {
    offsets.set(index, length + separator.length);
    length += separator.length + segment.text.length;
    return separator + segment.text;
  });
  return { text: text.length ? text.join("") : body, offsets };
}

export function extractedText(segments: (TextSegment | null)[], body: string) {
  return extractedTextLayout(segments, body).text;
}

export function ExtractedText({ segments, body, renderText, className }: {
  segments: (TextSegment | null)[];
  body: string;
  renderText: (text: string, index: number | null) => ReactNode;
  className: string;
}) {
  const parts = textParts(segments);
  return <article className={className} aria-label="提取文字纯文本">
    {parts.length ? parts.map(({ segment, index, separator }) =>
      <Fragment key={index}>{separator}{renderText(segment.text, index)}</Fragment>
    ) : renderText(body, null)}
  </article>;
}
