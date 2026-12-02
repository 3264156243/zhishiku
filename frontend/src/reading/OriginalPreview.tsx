import type { ComponentProps } from "react";

export interface Preview {
  image?: string | null;
  html?: string | null;
  pages: number;
  title?: string | null;
}

export const officeFormats = new Set(["docx", "xlsx", "pptx"]);
export const rasterFormats = new Set(["pdf", "png", "jpg", "jpeg"]);

export function documentFormat(filename: string) {
  return filename.split(".").at(-1)?.toLowerCase() ?? "";
}

export function previewPath(id: number, revision: number, page: number, historical = false) {
  return historical
    ? `/documents/${id}/versions/${revision}/preview?page=${page}`
    : `/documents/${id}/preview?revision=${revision}&page=${page}`;
}

export function slideAspectRatio(html?: string | null) {
  const match = html?.match(/aspect-ratio:\s*(\d+)\/(\d+)/);
  const ratio = match ? Number(match[1]) / Number(match[2]) : 16 / 9;
  return Number.isFinite(ratio) && ratio > 0 ? ratio : 16 / 9;
}

export function previewHasImage(image?: string | null): image is string {
  return !!image && /^[A-Za-z0-9+/=\s]+$/.test(image);
}

export function PreviewImage({ image, ...props }: Omit<ComponentProps<"img">, "src" | "srcSet"> & { image: string }) {
  return <img {...props} src={`data:image/png;base64,${image}`} />;
}

export function OfficePreview({ html, format, width, ...props }: Pick<ComponentProps<"iframe">, "className" | "style" | "title"> & {
  html: string;
  format: string;
  width?: number;
}) {
  const slides = format === "pptx";
  const source = `<!doctype html><html lang="zh-CN"><meta charset="utf-8">
    <meta name="viewport" content="width=device-width,initial-scale=1">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
    <style>
    *{box-sizing:border-box}html{background:#fff;color-scheme:light}body{margin:0;color:#22332d;font:16px/1.8 system-ui,sans-serif;overflow-wrap:anywhere}
    .preview-document{width:${width ? `${width}px` : "100%"};padding:${slides ? "0" : width ? "32px 38px" : "clamp(12px,4vw,38px)"}}
    p{margin-block:.65em;white-space:pre-wrap}img{display:block;max-width:100%;height:auto;object-fit:contain}
    table{border-collapse:collapse;max-width:100%}td,th{border:1px solid #d5ddd7;padding:.4em .65em;min-width:2em}th{background:#f1f4f2}
    .slide{position:relative;width:100%;overflow:hidden;container-type:inline-size}.shape{position:absolute;font-size:2.4cqw;line-height:1.3;overflow:hidden}.shape p{margin:0}.shape img{width:100%;height:100%;object-fit:contain}
    </style><body><main class="preview-document">${html}</main></body></html>`;
  return <iframe {...props} sandbox="" referrerPolicy="no-referrer" srcDoc={source} />;
}
