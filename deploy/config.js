/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

// Caddy serves the frontend, /api and /auth on one origin.
window.cisysConfig = {
  apiUrl: window.location.origin + "/api",
  keycloakUrl: window.location.origin + "/auth",
};
