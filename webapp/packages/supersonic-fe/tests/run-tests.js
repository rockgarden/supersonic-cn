/**
 * Test runner script for running all tests
 * Usage: node ./tests/run-tests.js
 */

const { execSync } = require('child_process');
const path = require('path');

console.log('🧪 Running all tests...\n');

try {
  // Run tests with coverage
  execSync('npm test -- --coverage', {
    stdio: 'inherit',
    cwd: path.join(__dirname, '..'),
  });

  console.log('\n✅ All tests passed!');
} catch (error) {
  console.error('\n❌ Tests failed!');
  process.exit(1);
}