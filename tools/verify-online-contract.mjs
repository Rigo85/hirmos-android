// Verify the same public fixture consumed by Android against the actual API schemas.
import {readFile} from 'node:fs/promises';
import {sessionResponseSchema,albumDetailSchema,albumListResponseSchema,playbackSnapshotSchema} from '../../packages/contracts/dist/index.js';
const fixture=JSON.parse(await readFile(new URL('../player/src/androidTest/assets/online-contract.json',import.meta.url),'utf8'));
sessionResponseSchema.parse(fixture.session);
albumDetailSchema.parse(fixture.album);
albumListResponseSchema.parse({albums:[fixture.album],nextCursor:null});
playbackSnapshotSchema.parse(fixture.playback);
console.log('Android online fixture: session, album, album-page, playback v6 match Hirmos schemas');
