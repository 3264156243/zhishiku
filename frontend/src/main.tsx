import React from "react";
import ReactDOM from "react-dom/client";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { App as AntApp } from "antd";
import App from "./App";
import { WorkspaceThemeProvider } from "./theme";
import "./styles.css";
import "./restore-session";

const queryClient = new QueryClient({
  defaultOptions: {
    queries: { retry: false, staleTime: 0, refetchOnWindowFocus: true },
  },
});
ReactDOM.createRoot(document.getElementById("root")!).render(
  <React.StrictMode>
    <QueryClientProvider client={queryClient}>
      <WorkspaceThemeProvider>
        <AntApp message={{ maxCount: 3 }}>
          <App />
        </AntApp>
      </WorkspaceThemeProvider>
    </QueryClientProvider>
  </React.StrictMode>,
);
