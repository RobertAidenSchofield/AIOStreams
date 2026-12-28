import assert from 'node:assert/strict';
import test from 'node:test';
import { parsePlaylist } from './playlist.js';
import { readXmltv } from './xmltv.js';
import {
  channelIn,
  parseGuideOverrides,
  withGuideOverrides,
} from './matching.js';

async function* chunks(...parts: string[]) {
  yield* parts;
}

function guide(id: string) {
  return { channels: new Map([[id, 0]]), names: new Map([['local news', id]]) };
}

test('an M3U channel maps to the requested XMLTV programme across chunks', async () => {
  const { entries } = await parsePlaylist(
    chunks(
      '#EXTM3U',
      '#EXTINF:-1 tvg-id="News-Old" group-title="News",Local News',
      'https://example.invalid/live.m3u8'
    )
  );
  const channel = entries[0];
  const overrides = parseGuideOverrides(' news-old = NEWS.us , kids=kids.xml ');
  const wants = withGuideOverrides(
    { keys: ['i:news-old'], daysBack: 0, id: 'base' },
    overrides,
    String
  );
  const channels = new Map<string, number>();
  const titles: string[] = [];
  await readXmltv(
    chunks(
      '<tv><channel id="news.us"><display-name>Other</display-name></channel><progra',
      'mme start="20261228120000 -0500" stop="20261228123000 -0500" channel="news.us"><title>Noon &amp; Weather</title></programme></tv>'
    ),
    {
      channel() {},
      wants: (id) => wants.keys.includes('i:' + id.toLowerCase()),
      programme(p) {
        channels.set(p.channel, titles.length);
        titles.push(p.title);
      },
    }
  );
  const target = { channels, names: new Map<string, string>() };
  const match = channelIn(
    [guide('news-old'), target],
    channel.tvgId,
    [channel.name],
    overrides
  );
  assert.ok(match);
  assert.equal(match[0], target);
  assert.equal(titles[channels.get(match[1])!], 'Noon & Weather');
  assert.equal(channel.url, 'https://example.invalid/live.m3u8');
});

test('a missing explicit target suppresses both automatic matches', () => {
  assert.equal(
    channelIn(
      [guide('a')],
      'A',
      ['Local News'],
      parseGuideOverrides('a=absent')
    ),
    undefined
  );
});

test('automatic matches retain exact, quality suffix and normalized name priority', () => {
  const first = guide('a');
  const second = guide('a@hd');
  assert.deepEqual(
    channelIn([first, undefined, second], 'A@HD', ['local news']),
    [second, 'a@hd']
  );
  assert.deepEqual(channelIn([first], 'A@HD', []), [first, 'a']);
  assert.deepEqual(channelIn([first], '', [' Local_NEWS ']), [first, 'a']);
});

test('the first available guide with the corrected ID wins', () => {
  const first = guide('b');
  assert.equal(
    channelIn(
      [undefined, first, guide('b')],
      'a',
      [],
      parseGuideOverrides('a=b')
    )?.[0],
    first
  );
});

test('large-guide filters stay independent across configurations', () => {
  const base = { keys: ['i:a'], id: 'original', daysBack: 2 };
  const apply = (raw: string) =>
    withGuideOverrides(base, parseGuideOverrides(raw), String);
  assert.equal(apply(''), base);
  assert.equal(apply('a=a'), base);
  assert.deepEqual(apply('a=b,c=b').keys, ['i:a', 'i:b']);
  assert.notEqual(apply('a=b').id, apply('a=c').id);
  assert.deepEqual(base.keys, ['i:a']);
});

test('invalid, duplicate and oversized rules fail without quoting input', () => {
  for (const raw of [
    'a',
    'a=',
    '=x',
    'a=x=y',
    'a=b, A=c',
    'a=b,',
    'a=x\u0000y',
    'a=' + 'x'.repeat(1023),
    Array.from({ length: 33 }, (_, i) => i + '=x').join(','),
  ])
    assert.throws(() => parseGuideOverrides(raw));
  assert.throws(
    () => parseGuideOverrides('private-token'),
    (err: Error) => !err.message.includes('private-token')
  );
});
