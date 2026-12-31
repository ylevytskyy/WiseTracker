import { isDevClientLink } from '../setup';

describe('isDevClientLink', () => {
  it.each([
    'wisetracker-family://expo-development-client/?url=http%3A%2F%2Flocalhost%3A8081',
    'wisetracker-family://expo-development-client',
    'exp+wisetracker-family://expo-development-client/?url=http%3A%2F%2Flocalhost%3A8081',
    'test.invalid.wisetracker.family://expo-development-client/?url=x',
  ])('recognises the development client link %s', (url) => {
    expect(isDevClientLink(url)).toBe(true);
  });
  it.each([
    'wisetracker-family://pair?url=https://x.org&code=K7M2QX',
    'wisetracker-family://setup?url=https://x.org&token=t',
    'https://example.org/expo-development-client',
    '',
  ])('does not treat %s as one', (url) => {
    expect(isDevClientLink(url)).toBe(false);
  });
});
