import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import '@liberation-data/desk/desk.css'
import './app.css'
import { App } from './App'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
)
