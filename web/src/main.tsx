import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import './index.css'
import App from './App.tsx'
import Offline from './pages/Offline.tsx'
import { registerShareTarget } from './shared.ts'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    {window.location.pathname === '/offline' ? <Offline /> : <App />}
  </StrictMode>,
)

if (window.location.pathname !== '/offline') registerShareTarget()
