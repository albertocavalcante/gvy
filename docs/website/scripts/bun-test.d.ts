// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

declare module 'bun:test' {
  interface Matchers<T> {
    toBe(expected: unknown): void;
    toEqual(expected: unknown): void;
    toContain(expected: unknown): void;
    toHaveLength(expected: number): void;
    toHaveProperty(key: string): void;
    toBeGreaterThan(expected: number): void;
    toBeGreaterThanOrEqual(expected: number): void;
    toBeLessThanOrEqual(expected: number): void;
    toBeNull(): void;
    toStartWith(expected: string): void;
    toThrow(expected?: string | RegExp): void;
    toMatchObject(expected: Record<string, unknown>): void;
    not: Matchers<T>;
    rejects: {
      toThrow(expected?: string | RegExp): Promise<void>;
      toMatchObject(expected: Record<string, unknown>): Promise<void>;
    };
  }

  export function test(name: string, fn: () => void | Promise<void>): void;
  export function expect<T>(actual: T): Matchers<T>;
}

declare const Bun: {
  file(path: string): {
    exists(): Promise<boolean>;
  };
};
