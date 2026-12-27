/*
 * PF-MR2-07: how the page marks 待确认 segments. The role on each reference is written once, by the
 * server when it publishes the report; this file only reads that field and the question status, and
 * every text comes from packages/contracts/pending-role-text.json. The export (RefRoleText.java)
 * reads the same file; both sides render packages/contracts/ref-role-render-cases.json in their tests.
 */
import text from '../../../../packages/contracts/pending-role-text.json';

const rolesRecorded = report => Number(report?.report_schema || 0) >= text.role_marked_from_schema;
const uncertain = question => question?.status === 'uncertain';

/** The marker next to one reference, or null. Older reports never mark a single reference. */
export function refRoleMarker(report, ref) {
  return rolesRecorded(report) && ref?.role === text.pending_role ? text.ref_marker : null;
}

/** One line above the reference lists of a 待确认 question in a report that recorded no roles, or null. */
export function legacyRoleNotice(report, question) {
  return !rolesRecorded(report) && uncertain(question) ? text.legacy_notice : null;
}

/** The line in front of the practice card and the revised answer, decided by the question status, or null. */
export function pendingAdviceNotice(question) {
  return uncertain(question) ? text.advice_notice : null;
}
