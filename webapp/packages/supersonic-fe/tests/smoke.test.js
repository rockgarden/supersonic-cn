/**
 * Minimal smoke test to verify test infrastructure
 */

describe('Smoke Tests', () => {
  it('should run basic test', () => {
    expect(1 + 1).toBe(2);
  });

  it('should have access to localStorage mock', () => {
    expect(localStorage).toBeDefined();
    expect(typeof localStorage.setItem).toBe('function');
  });

  it('should have access to window.matchMedia mock', () => {
    expect(window.matchMedia).toBeDefined();
    expect(typeof window.matchMedia).toBe('function');
  });
});