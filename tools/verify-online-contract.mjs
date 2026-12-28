// Verify the same public fixture consumed by Android against the actual API schemas.
import {readFile} from 'node:fs/promises';
import {resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import assert from 'node:assert/strict';
const files = process.env.HIRMOS_CONTRACTS_DIR
  ? pathToFileURL(resolve(process.env.HIRMOS_CONTRACTS_DIR) + '/')
  : new URL('../../packages/contracts/dist/', import.meta.url);
const {artistDetailSchema,artistListResponseSchema,libraryStatsResponseSchema,libraryHomeResponseSchema,habitsResponseSchema,
  offlineListenBatchSchema,offlineListenAckSchema,
  trackListResponseSchema,genreDetailResponseSchema,lyricsResponseSchema,resolveTracksResponseSchema,
  resolveTracksRequestSchema,sessionResponseSchema,albumDetailSchema,albumListResponseSchema,
  playbackSnapshotSchema,playbackControlSchema,searchResponseSchema,PLAYBACK_PROTOCOL_VERSION} =
  await import(new URL('index.js', files));
const {queueEditSchema} = await import(new URL('queue.js', files));
assert.equal(PLAYBACK_PROTOCOL_VERSION,6);
const fixture=JSON.parse(await readFile(new URL('../player/src/androidTest/assets/online-contract.json',import.meta.url),'utf8'));
sessionResponseSchema.parse(fixture.session);
const batch=offlineListenBatchSchema.parse(fixture.offline);
assert.deepEqual(offlineListenAckSchema.parse(fixture.ack).accepted,batch.reports.map(r=>r.id));
albumDetailSchema.parse(fixture.album);
albumListResponseSchema.parse({albums:[fixture.album],nextCursor:null});
const {sessionId,queueRevision}=playbackSnapshotSchema.parse(fixture.playback);
if (playbackControlSchema) {
  assert.deepEqual(playbackControlSchema.parse(fixture.ended),fixture.ended);
} else {
  assert.ok(process.argv.includes('--legacy-v6'), 'Missing playbackControlSchema. Use --legacy-v6 only for the earlier v6 server.');
  console.warn('Earlier v6 server: skipped server validation of the ended command with knownQueue.');
}
assert.deepEqual(fixture.ended.knownQueue,{sessionId,queueRevision});
searchResponseSchema.parse({artists:[fixture.artist],albums:[fixture.album],tracks:fixture.album.tracks,nextCursor:null});
const {tracks}=fixture.album;
libraryStatsResponseSchema.parse(fixture.stats);
const withCounts = item => ({ ...item, ...fixture.habitMetrics });
libraryHomeResponseSchema.parse({recentlyPlayed:tracks,topArtists:[withCounts(fixture.artist)],habitsSince:null,recentlyAdded:[fixture.album],rediscover:[]});
for (const [kind,item] of Object.entries({artists:fixture.artist,albums:fixture.album,tracks:tracks[0]})) {
  habitsResponseSchema.parse({kind,period:'30d',dataSince:null,artists:[],albums:[],tracks:[],[kind]:[withCounts(item)],nextCursor:null});
}
artistListResponseSchema.parse({artists:[fixture.artist],total:1,nextCursor:null});
artistDetailSchema.parse({...fixture.artist,albums:[fixture.album],songCount:1,genres:[],biography:null,
  externalUrl:null,similarArtists:[],topTracks:tracks});
trackListResponseSchema.parse({tracks,nextCursor:null});
genreDetailResponseSchema.parse({genre:'Rock',albums:[fixture.album],tracks});
lyricsResponseSchema.parse(fixture.lyrics);
resolveTracksRequestSchema.parse({references:[tracks[0].id,'another']});
resolveTracksResponseSchema.parse({tracks,failures:[{reference:'another',code:'timeout',retryAfterMs:1000}]});
assert.deepEqual(queueEditSchema.parse(fixture.selectItem),fixture.selectItem);
assert.equal(fixture.selectItem.expectedQueueRevision,queueRevision);
assert.equal(fixture.selectItem.currentQueueItemId,fixture.playback.currentQueueItemId);
console.log('Android fixtures for sessions, catalog, playback v6, queue, lyrics and offline listening match Hirmos schemas');
