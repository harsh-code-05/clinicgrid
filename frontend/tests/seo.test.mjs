import test from 'node:test'
import assert from 'node:assert/strict'
import { pageHead, pages } from '../src/seo.js'

test('only home and discovery have public URLs and structured data', () => {
  assert.deepEqual([...pages.keys()], ['/', '/discover'])
  for (const path of pages.keys()) {
    const html = pageHead(path, '/hero.png')
    const url = 'https://clinicgrid.tech' + path
    assert.ok(html.includes('rel="canonical" href="' + url + '"'))
    assert.ok(html.includes('property="og:url" content="' + url + '"'))
    assert.equal(JSON.parse(html.match(/<script[^>]*>(.*?)<\/script>/)[1]).url, url)
    assert.doesNotMatch(html, /noindex/)
  }
  assert.equal(pageHead('/discover/', '/hero.png'), pageHead('/discover', '/hero.png'))
})

test('account and unknown routes never expose their path or inherit public metadata', () => {
  for (const path of ['/patient/bills/123', '/admin', '/doctor', '/login', '/register/patient', '/unknown']) {
    const html = pageHead(path, '/hero.png')
    assert.match(html, /noindex/)
    assert.doesNotMatch(html, /canonical|og:|ld\+json/)
    assert.ok(!html.includes(path))
  }
})
