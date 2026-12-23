import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import './index.css'
import App from './App.tsx'
import Offline from './pages/Offline.tsx'
import { registerShareTarget, SHARE_PATH, takeShared } from './shared.ts'

if (window.location.pathname === SHARE_PATH) takeShared()

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    {window.location.pathname === '/offline' ? <Offline /> : <App />}
  </StrictMode>,
)

if (window.location.pathname !== '/offline') registerShareTarget()
