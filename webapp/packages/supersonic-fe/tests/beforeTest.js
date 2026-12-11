/**
 * Pre-test setup script
 * This script runs before tests to prepare the test environment
 */

const { execSync } = require('child_process');
const path = require('path');

console.log('🧪 Preparing test environment...');

// Check if we're in the right directory
const packageJsonPath = path.join(__dirname, '..', 'package.json');
try {
  require(packageJsonPath);
} catch (error) {
  console.error('❌ Error: package.json not found. Please run from the project root.');
  process.exit(1);
}

console.log('✅ Test environment ready');