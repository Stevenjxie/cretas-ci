import type { Resource } from 'i18next';

// Metro requires statically analyzable imports. Both Metro and Jest generate these
// literal requires from the Web locale manifest before loading app modules.
export const resources: Resource = require('./generated/resources.js');
export type Resources = typeof resources;
