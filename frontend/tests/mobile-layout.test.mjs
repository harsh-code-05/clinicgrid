import test from 'node:test';
import assert from 'node:assert/strict';
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { execFileSync } from 'node:child_process';
import { createServer } from 'vite';
import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

const chrome = ['/usr/bin/google-chrome', '/usr/bin/chromium'].find(existsSync);

test('mobile layout keeps discovery and assistant controls inside the viewport', {skip: !chrome}, async () => {
  const dir = mkdtempSync(join(tmpdir(), 'clinicgrid-layout-'));
  const vite = await createServer({server: { middlewareMode: true, hmr: false }, appType: 'custom'});
  try {
    const search = (await vite.ssrLoadModule('/src/components/DiscoverySearchForm.jsx')).default;
    const assistant = (await vite.ssrLoadModule('/src/components/PatientAIAssistant.jsx')).default;
    const css = ['index.css','pages/PublicPages.css','components/PatientAIAssistant.css']
      .map(file => readFileSync('src/' + file, 'utf8')).join('\n');
    const html = '<style>' + css + '</style><div class="hms-public"><div class="hms-container">' +
      renderToStaticMarkup(createElement(search, {compact:true, specializations:[{id:1,name:'Cardiology'}]})) +
      '</div></div>' + renderToStaticMarkup(createElement(assistant));
    const widths = [320,360,390,768];
    const frames = widths.map(w => '<iframe width="' + w + '" height="900"></iframe>').join('');
    const page = join(dir, 'layout.html');
    writeFileSync(page, frames + `<script>
      const failures = [];
      for (const frame of document.querySelectorAll('iframe')) {
        const doc = frame.contentDocument;
        doc.body.innerHTML = ${JSON.stringify(html)};
        for (const selector of ['.discovery-search select','.discovery-search button[type=submit]', '.assistant-sidebar button','.patient-assistant textarea','.assistant-composer button']) {
          const controls = doc.querySelectorAll(selector);
          if (!controls.length) failures.push('Missing ' + selector);
          for (const el of controls) {
            const r = el.getBoundingClientRect();
            if (!r.width || r.left < -1 || r.right > frame.clientWidth + 1) failures.push([frame.width,selector,r.left,r.right]);
          }
        }
      }
      document.body.innerText = JSON.stringify(failures);
    </script>`);
    const dump = execFileSync(chrome, ['--headless','--disable-gpu','--disable-background-networking',
      '--user-data-dir=' + dir + '/profile','--dump-dom',pathToFileURL(page).href],
      {encoding:'utf8',timeout:30000,stdio:['ignore','pipe','pipe']});
    assert.match(dump, /<body>\[\]<\/body>/);
  } finally {
    await vite.close();
    rmSync(dir, {recursive:true,force:true});
  }
});
