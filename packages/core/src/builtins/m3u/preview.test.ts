import assert from 'node:assert/strict';
import test from 'node:test';
import { previewFiles, previewRows, updateRule } from './preview.js';

async function* parts(...items: string[]) {
  yield* items;
}
const url = 'https://example.invalid/private-token';
const programme = (id: string) =>
  `<programme channel="${id}" start="20261228120000 +0000" stop="20261228130000 +0000"><title>Noon</title></programme>`;
const guide = () =>
  parts(
    '<tv><channel id="east"><display-name>News</display-name></channel>',
    '<channel id="west"><display-name>NEWS</display-name></channel>',
    programme('east'),
    programme('west'),
    '</tv>'
  );

test('preview collapses alternate streams and flags ambiguous names', async () => {
  const entry = '#EXTINF:-1 tvg-id="Old" group-title="Local",News';
  const data = await previewFiles(
    parts('#EXTM3U', entry, url, entry, url + '2'),
    guide()
  );
  assert.equal(data.groups, 1);
  const rows = previewRows(data, '');
  assert.equal(rows.length, 1);
  assert.equal(rows[0].status, 'Ambiguous name');
  assert.equal(rows[0].id, 'east');
  const next = updateRule('other=east', 'Old', 'west');
  assert.equal(previewRows(data, next)[0].id, 'west');
  assert.equal(updateRule(next, 'OLD', ''), 'other=east');
  assert.equal(previewRows(data, 'old=absent')[0].status, 'Missing target');
});

test('no stream fallback URL, headers or playlist guide URLs reach preview state', async () => {
  const data = await previewFiles(
    parts(
      '#EXTM3U url-tvg="' + url + '"',
      '#EXTINF:-1,',
      url + '|User-Agent=secret'
    ),
    guide()
  );
  assert.equal(data.stations[0].name, 'Unnamed channel');
  assert.equal(previewRows(data, '')[0].editable, false);
  assert.doesNotMatch(JSON.stringify(data), /private-token|secret/);
});

test('programme-only feeds match IDs and empty schedules stay unmatched', async () => {
  const data = await previewFiles(
    parts(
      '#EXTINF:-1 tvg-id="East@HD",Local',
      url,
      '#EXTINF:-1 tvg-id="west",World',
      url + '2'
    ),
    parts(
      '<tv><channel id="west"><display-name>World</display-name></channel>',
      programme('east'),
      '</tv>'
    )
  );
  assert.deepEqual(
    previewRows(data, '').map((row) => row.status),
    ['ID match', 'Unmatched']
  );
});

test('reject unusable files and corrections without leaking file data', async () => {
  await assert.rejects(
    previewFiles(parts(url), guide()),
    /No playlist channels/
  );
  await assert.rejects(
    previewFiles(parts('#EXTINF:-1,News', url), parts('<tv/>')),
    /No XMLTV data/
  );
  assert.throws(() => updateRule('', 'news', 'a,b'));
  assert.throws(() => updateRule('', 'news', url));
  assert.throws(() => updateRule('a=b,a=c', 'news', 'east'));
});
