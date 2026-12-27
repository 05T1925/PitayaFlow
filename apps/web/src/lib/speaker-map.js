/*
 * PF-CONFIRM-02 A: map machine speaker ids to roles in one step (D4/D69).
 *
 * The machine only knows "speaker-0" and "speaker-1"; who is the interviewer is the user's call.
 * These helpers summarise each speaker so the user can listen and decide, and apply that decision
 * to a draft. They never guess a role, never touch the input, and never save anything.
 */
export const SPEAKER_ROLES = ['ME', 'INTERVIEWER', 'UNKNOWN'];
const NO_SPEAKER = '';

const span = segment => Math.max(0, (Number(segment.endMs) || 0) - (Number(segment.startMs) || 0));

/**
 * Per-speaker totals in order of first appearance.
 * @param {Array<{id:string,startMs:number,endMs:number,speakerId?:string,role?:string}>} segments
 * @returns {Array<{speakerId:string,count:number,durationMs:number,firstStartMs:number,
 *   longestIds:string[],roles:{ME:number,INTERVIEWER:number,UNKNOWN:number}}>}
 */
export function speakerSummary(segments) {
  const bySpeaker = new Map();
  for (const segment of segments || []) {
    const speakerId = typeof segment.speakerId === 'string' ? segment.speakerId : NO_SPEAKER;
    let entry = bySpeaker.get(speakerId);
    if (!entry) {
      entry = {speakerId, count: 0, durationMs: 0, firstStartMs: Number.POSITIVE_INFINITY, members: [],
        roles: {ME: 0, INTERVIEWER: 0, UNKNOWN: 0}};
      bySpeaker.set(speakerId, entry);
    }
    entry.count += 1;
    entry.durationMs += span(segment);
    entry.firstStartMs = Math.min(entry.firstStartMs, Number(segment.startMs) || 0);
    entry.members.push(segment);
    const role = SPEAKER_ROLES.includes(segment.role) ? segment.role : 'UNKNOWN';
    entry.roles[role] += 1;
  }
  return [...bySpeaker.values()]
    .sort((left, right) => left.firstStartMs - right.firstStartMs || left.speakerId.localeCompare(right.speakerId))
    .map(({members, ...entry}) => ({
      ...entry,
      // Only used to jump the player; ties keep the earlier segment first.
      longestIds: [...members].sort((left, right) => span(right) - span(left) || left.startMs - right.startMs)
        .slice(0, 3).map(segment => segment.id),
    }));
}

/**
 * A new draft where every segment of a mapped speaker carries the chosen role. Speakers missing from
 * the map, and values that are not a known role, leave the segment's current role in place.
 * @param {Array<object>} segments
 * @param {Record<string,string>} map speakerId -> 'ME' | 'INTERVIEWER' | 'UNKNOWN'
 */
export function applySpeakerMap(segments, map) {
  const chosen = map || {};
  return (segments || []).map(segment => {
    const speakerId = typeof segment.speakerId === 'string' ? segment.speakerId : NO_SPEAKER;
    const role = Object.hasOwn(chosen, speakerId) ? chosen[speakerId] : undefined;
    return SPEAKER_ROLES.includes(role) ? {...segment, role} : {...segment};
  });
}
