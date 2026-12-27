/** Presentation only: the server summary owns classification and order. Indices are zero-based. */
export function deriveQuestionView(questions = [], summary = {}) {
  const entry = index => ({question:questions[index], index});
  const preparation = (summary.preparation || []).map(entry);
  const verification = (summary.verification || []).map(entry);
  const top = preparation.slice(0, (summary.preparation_top || []).length);
  const ranked = [...preparation, ...verification];
  return {top, rest:ranked.slice(top.length), ranked, verification, total:ranked.length};
}
