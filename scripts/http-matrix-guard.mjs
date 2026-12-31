// Keeps the matrix rows from printing a test token: a line that holds the run's seed is replaced and flagged.
export function withholdSeed(text, seed) {
  if (!seed || !String(text).includes(seed)) return { text, leaked: false };
  return { text: '[output withheld: it held a test token]', leaked: true };
}
