import test from 'node:test'
import assert from 'node:assert/strict'
import { SARVAIKAM_URL, sarvaikamLink } from '../src/sarvaikam.js'

test('Sarvaikam links point at ai.sarvaikam.com over HTTPS', () => {
  assert.equal(SARVAIKAM_URL, 'https://ai.sarvaikam.com/')
  assert.equal(sarvaikamLink(), 'https://ai.sarvaikam.com/')
  assert.equal(sarvaikamLink('/code.html#build'), 'https://ai.sarvaikam.com/code.html#build')
})
