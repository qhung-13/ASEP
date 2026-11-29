// Run in the independent networkless verifier. Only the selected candidate
// source file is supplied. The worker never receives this oracle.
import { readFileSync } from 'node:fs';
import { createContext, SourceTextModule, runInContext } from 'node:vm';

const source = readFileSync('/candidate/pricing.js');
if (source.length === 0 || source.length > 8192) {
  throw new Error('Unexpected pricing source size');
}

// The container is the security boundary. The VM keeps ordinary module code
// away from the verifier's process, filesystem APIs and result stream.
const context = createContext(Object.create(null), {
  codeGeneration: { strings: false, wasm: false },
});
const candidate = new SourceTextModule(source.toString('utf8'), { context });
await candidate.link(() => { throw new Error('Candidate imports are forbidden'); });
await candidate.evaluate({ timeout: 500 });
Object.defineProperty(context, 'priceUnderTest', {
  value: candidate.namespace.calculateDiscountedPrice,
});
if (typeof context.priceUnderTest !== 'function') {
  throw new Error('Pricing function was not discovered');
}

const cases = [
  ['percentage', 'priceUnderTest(100, 20) === 80'],
  ['fractional percentage', 'priceUnderTest(200, 12.5) === 175'],
  ['zero discount', 'priceUnderTest(10, 0) === 10'],
  ['full discount', 'priceUnderTest(10, 100) === 0'],
  ['zero price', 'priceUnderTest(0, 25) === 0'],
  ['negative price', 'rejects(-1, 10)'],
  ['negative discount', 'rejects(10, -1)'],
  ['discount above 100', 'rejects(10, 101)'],
];
const results = cases.map(([name, expression]) => {
  const passed = runInContext(`(() => {
    function rejects(price, discount) {
      try { priceUnderTest(price, discount); } catch { return true; }
      return false;
    }
    return ${expression};
  })()`, context, { timeout: 500 }) === true;
  return { name, passed };
});
const failed = results.filter(({ passed }) => !passed).length;
process.stdout.write(JSON.stringify({
  profile: 'vn-t16-pricing-oracle-v1',
  discovered: cases.length,
  executed: results.length,
  skipped: 0,
  failed,
  results,
}) + '\n');
process.exitCode = failed === 0 ? 0 : 1;
