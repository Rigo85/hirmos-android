// Verify the same public fixture consumed by Android against the actual API schemas.
import {readFile} from 'node:fs/promises';
import assert from 'node:assert/strict';
import {sessionResponseSchema,albumDetailSchema,albumListResponseSchema,playbackSnapshotSchema,playbackControlSchema,searchResponseSchema} from '../../packages/contracts/dist/index.js';
const fixture=JSON.parse(await readFile(new URL('../player/src/androidTest/assets/online-contract.json',import.meta.url),'utf8'));
sessionResponseSchema.parse(fixture.session);
albumDetailSchema.parse(fixture.album);
albumListResponseSchema.parse({albums:[fixture.album],nextCursor:null});
const {sessionId,queueRevision}=playbackSnapshotSchema.parse(fixture.playback);
assert.deepEqual(playbackControlSchema.parse(fixture.ended),fixture.ended);
assert.deepEqual(fixture.ended.knownQueue,{sessionId,queueRevision});
searchResponseSchema.parse({artists:[fixture.artist],albums:[fixture.album],tracks:fixture.album.tracks,nextCursor:null});
console.log('Android online fixture: session, album, album-page, search, playback v6 and natural end match Hirmos schemas');
