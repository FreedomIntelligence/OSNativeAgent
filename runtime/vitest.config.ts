import { defineConfig } from 'vitest/config'

export default defineConfig({
  test: {
    include: ['dsh-osnative/src/**/*.spec.ts'],
    exclude: ['**/lib/**', '**/node_modules/**'],
  },
})
