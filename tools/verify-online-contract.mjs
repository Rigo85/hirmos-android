// Verify the same public fixture consumed by Android against the actual API schemas.
import {readFile} from 'node:fs/promises';
import {resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
const files = process.env.HIRMOS_CONTRACTS_DIR
  ? pathToFileURL(resolve(process.env.HIRMOS_CONTRACTS_DIR) + '/')
  : new URL('../../packages/contracts/dist/', import.meta.url);
const {artistDetailSchema,artistListResponseSchema,libraryStatsResponseSchema,libraryHomeResponseSchema,habitsResponseSchema,
  offlineListenBatchSchema,offlineListenAckSchema,accountSessionsResponseSchema,accountSessionsQuerySchema,
  revokeAccountSessionsSchema,changePasswordRequestSchema,listenBrainzConnectSchema,listenBrainzRenewSchema,listenBrainzRetrySchema,
  trackListResponseSchema,favoriteTrackRequestSchema,favoriteTrackResponseSchema,genreDetailResponseSchema,lyricsResponseSchema,resolveTracksResponseSchema,
  resolveTracksRequestSchema,sessionResponseSchema,albumDetailSchema,albumListResponseSchema,
  playbackSnapshotSchema,playbackControlSchema,searchResponseSchema,PLAYBACK_PROTOCOL_VERSION} =
  await import(new URL('index.js', files));
const {queueEditSchema} = await import(new URL('queue.js', files));
const {playlistCommandSchema,PLAYLIST_CAPACITY} = await import(new URL('playlists.js', files));
assert.equal(PLAYBACK_PROTOCOL_VERSION,6);
const fixture=JSON.parse(await readFile(new URL('../player/src/androidTest/assets/online-contract.json',import.meta.url),'utf8'));
sessionResponseSchema.parse(fixture.session);
const account=JSON.parse(await readFile(new URL('../player/src/androidTest/assets/account-contract.json',import.meta.url),'utf8'));
assert.deepEqual(accountSessionsResponseSchema.parse(account.sessions),account.sessions);
assert.equal(accountSessionsQuerySchema.parse({offset:'10000'}).offset,10000);
assert.equal(accountSessionsQuerySchema.safeParse({offset:10001}).success,false);
for (const scope of ['all','others']) revokeAccountSessionsSchema.parse({scope});
assert.equal(revokeAccountSessionsSchema.safeParse({scope:'all',userId:randomUUID()}).success,false);
const currentPassword=randomUUID(),token=randomUUID(),requestId=randomUUID();
for (const length of [11,12,1024,1025]) {
  assert.equal(changePasswordRequestSchema.safeParse({currentPassword,newPassword:'x'.repeat(length)}).success,
    length>=12 && length<=1024);
}
listenBrainzConnectSchema.parse({token,consent:true});
assert.equal(listenBrainzConnectSchema.safeParse({token,consent:false}).success,false);
listenBrainzRenewSchema.parse({token,requestId});
listenBrainzRetrySchema.parse({requestId});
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
assert.equal(PLAYLIST_CAPACITY,5000);
const commandId = fixture.selectItem.commandId;
const playlistId = '11111111-3333-4333-8333-555555555555';
const itemIds = [fixture.playback.currentQueueItemId];
const owned = {playlistId,expectedRevision:3};
for (const command of [
  {action:'create',name:'Mix',description:''},
  {action:'from-queue',name:'Next',description:'',scope:'remaining',expectedQueueRevision:queueRevision,currentQueueItemId:itemIds[0]},
  {...owned,action:'rename',name:'Mix',description:'My list'},
  {...owned,action:'duplicate',name:'Copy'},
  {...owned,action:'add',trackRefs:tracks.map(t=>t.id),duplicates:'skip'},
  {...owned,action:'move',itemIds,beforeId:null},
  {...owned,action:'remove',itemIds},
  {...owned,action:'delete'}
]) assert.deepEqual(playlistCommandSchema.parse({commandId,...command}),{commandId,...command});
for (const favorite of [true,false]) {
  const reference = tracks[0].id;
  assert.deepEqual(favoriteTrackRequestSchema.parse({favorite}), {favorite});
  assert.deepEqual(favoriteTrackResponseSchema.parse({favorite,reference}), {favorite,reference});
  trackListResponseSchema.parse({tracks:[{...tracks[0],favorite}],nextCursor:'50'});
}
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
if (process.argv.includes('--legacy-v6')) {
  assert.equal(queueEditSchema.safeParse(fixture.playNow).success, false);
} else {
  assert.equal(playbackSnapshotSchema.parse(fixture.playback).supportsPlayNow,true);
  assert.deepEqual(queueEditSchema.parse(fixture.playNow),fixture.playNow);
  for (const key of ['sessionId','keepRemote','leaseEpoch','attempt','trackRef']) {
    const command=structuredClone(fixture.playNow);
    delete command.operation[key];
    assert.equal(queueEditSchema.safeParse(command).success,false);
  }
}
const prepared = playbackSnapshotSchema.parse({
  ...fixture.playback, currentQueueItemId: null, playbackInstanceId: null, currentTrackRef: null,
  status: 'stopped', renderPhase: 'unknown', queuePastCount: 1, queueManuallyEdited: true,
  queueUndo: {id: commandId, expiresAt: fixture.playback.leaseExpiresAt},
  queue: [...fixture.playback.queue, {
    id: fixture.selectItem.operation.itemId, trackRef: 'other', origin: 'user', ordinal: 1, priority: true,
  }],
});
assert.equal(prepared.queue[prepared.queuePastCount].priority, true);
assert.equal(prepared.queueUndo.id, commandId);
assert.equal(prepared.queueManuallyEdited, true);
for (const operation of fixture.queueOperations) {
  const edit = {...fixture.selectItem, operation};
  assert.deepEqual(queueEditSchema.parse(edit), edit);
  const idle = {...edit, currentQueueItemId: null, playbackInstanceId: null, expectedStatus: 'stopped'};
  assert.deepEqual(queueEditSchema.parse(idle), idle);
}
assert.equal(fixture.selectItem.expectedQueueRevision,queueRevision);
assert.equal(fixture.selectItem.currentQueueItemId,fixture.playback.currentQueueItemId);
console.log('Android fixtures for account, sessions, ListenBrainz requests, catalog, favorites, playlists, playback v6, queue, lyrics and offline listening match Hirmos schemas');
