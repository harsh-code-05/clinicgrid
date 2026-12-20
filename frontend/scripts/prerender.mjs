import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { dirname } from 'node:path'
import { createElement as h } from 'react'
import { renderToString } from 'react-dom/server'
import { MemoryRouter } from 'react-router-dom'
import { createServer } from 'vite'
import { origin, pages, pageHead } from '../src/seo.js'

const template = await readFile('dist/index.html', 'utf8')
const manifest = JSON.parse(await readFile('dist/.vite/manifest.json', 'utf8'))
const image = '/' + manifest['src/assets/discovery/hero-consultation.png'].file
async function emit(path, body = '') {
  const file = 'dist' + (path === '/' ? '/index' : path) + '.html'
  const html = template.replace('<title data-seo>ClinicGrid</title>', () => pageHead(path, image))
    .replace('<div id="root"></div>', () => `<div id="root">${body}</div>`)
  await mkdir(dirname(file), { recursive: true })
  await writeFile(file, html)
}

// Render anonymous first paint only. Effects fetch availability in the browser.
const vite = await createServer({ server: { middlewareMode: true, hmr: false, watch: null }, appType: 'custom' })
try {
  for (const [path, name] of [['/', 'HomePage'], ['/discover', 'DoctorDiscoveryPage']]) {
    const { default: Page } = await vite.ssrLoadModule('/src/pages/' + name + '.jsx')
    let body = renderToString(h(MemoryRouter, { initialEntries: [path] }, h(Page)))
    for (const [src, asset] of Object.entries(manifest)) {
      body = body.replaceAll('"/' + src + '"', '"/' + asset.file + '"')
    }
    if (!body.includes('<h1') || body.includes('"/src/')) throw Error('Invalid HTML for ' + path)
    await emit(path, body)
  }
} finally {
  await vite.close()
}

for (const path of ['/login', '/register', '/register/patient', '/register/doctor',
  '/unauthorized', '/patient', '/doctor', '/admin']) await emit(path)

const urls = [...pages.keys()].map(path => '  <url><loc>' + origin + path + '</loc></url>')
await writeFile('dist/sitemap.xml', `<?xml version="1.0" encoding="UTF-8"?>
<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
${urls.join('\n')}
</urlset>
`)
await writeFile('dist/robots.txt', 'User-agent: *\nAllow: /\n\nSitemap: ' + origin + '/sitemap.xml\n')
await writeFile('dist/404.html', '<!doctype html><html lang="en"><meta charset="utf-8"><meta name="robots" content="noindex"><title>Page not found | ClinicGrid</title><h1>Page not found</h1><a href="/">Return to ClinicGrid</a></html>')
