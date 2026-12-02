import { compareLines } from "../revisionDiff";

self.onmessage = (event: MessageEvent<{ before: string; after: string }>) => {
  self.postMessage(compareLines(event.data.before, event.data.after));
};
