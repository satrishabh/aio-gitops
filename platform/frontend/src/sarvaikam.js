// Sarvaikam, the AI assistant that works with AIO (same sign-in): ai.sarvaikam.com.
// Override at build time with VITE_SARVAIKAM_URL (for example a staging copy).
export const SARVAIKAM_URL = (import.meta.env?.VITE_SARVAIKAM_URL || 'https://ai.sarvaikam.com/').replace(/\/?$/, '/')

/** A link into Sarvaikam; `path` like 'code.html' or 'code.html#build'. */
export const sarvaikamLink = (path = '') => SARVAIKAM_URL + String(path).replace(/^\/+/, '')
