import { createRoot } from "react-dom/client";
import { App } from "./employee/App";
import "./employee/styles.css";
import "./restore-session";

createRoot(document.getElementById("root")!).render(<App adminUrl="/admin" />);
