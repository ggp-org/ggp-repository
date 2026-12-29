import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { GgpAuthProvider } from '@ggp/ui';
import '@ggp/ui/styles/tokens.css';
import './app.css';
import { App } from './App.js';

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <GgpAuthProvider apiBaseUrl="https://tiltyard.ggp.org">
      <App />
    </GgpAuthProvider>
  </StrictMode>
);
