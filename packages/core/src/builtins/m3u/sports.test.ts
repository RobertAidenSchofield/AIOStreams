import test from 'node:test';
import assert from 'node:assert/strict';
import { parseScoreboard, rankChannels } from './sports.js';
import { readXmltv } from './xmltv.js';

const kickoff = '2026-10-01T20:00:00Z';
const event = {
  id: '123',
  date: kickoff,
  status: { type: { state: 'in', shortDetail: 'Q3' } },
  competitions: [
    {
      competitors: [
        {
          homeAway: 'away',
          team: {
            displayName: 'New York Giants',
            name: 'Giants',
            abbreviation: 'NYG',
          },
          score: '0',
        },
        {
          homeAway: 'home',
          team: {
            displayName: 'New York Jets',
            name: 'Jets',
            abbreviation: 'NYJ',
          },
          score: 17,
        },
      ],
    },
  ],
};
const [game] = parseScoreboard({ events: [event] });
const listing = {
  ChannelId: 'one',
  Name: 'Jets vs Giants',
  StartDate: kickoff,
  EndDate: '2026-10-01T22:00:00Z',
};
const channels = [
  { Id: 'one', Name: 'Sports' },
  { Id: 'two', Name: 'Local' },
  { Id: 'three', Name: 'NYG at NYJ' },
];

test('scoreboard keeps zero scores, labels home correctly and drops incomplete events', () => {
  const parsed = parseScoreboard({
    events: [null, {}, event, { ...event, competitions: [] }],
  });
  assert.equal(parsed.length, 1);
  assert.equal(game.home.name, 'New York Jets');
  assert.equal(game.home.score, '17');
  assert.equal(game.away.score, '0');
  assert.equal(game.status, 'Q3');
  assert.throws(() => parseScoreboard({}));
});

test('both opponents are required as whole words within the kickoff window', () => {
  for (const bad of [
    { Name: 'New York Giants highlights' },
    { Name: 'Jets vs Giantsville' },
    { EndDate: kickoff },
    { StartDate: '2026-10-01T16:00:00Z' },
    { ChannelId: 'unknown' },
  ])
    assert.deepEqual(
      rankChannels(game, [{ ...listing, ...bad }], channels.slice(0, 1)),
      []
    );
});

test('prefer headline over description and channel name, keeping one result per channel', () => {
  const rows = rankChannels(
    game,
    [
      { ...listing, Name: 'NFL', Overview: 'New York Giants at Jets' },
      { ...listing, ChannelId: 'two', Name: 'NYG @ NYJ' },
      { ...listing, ChannelId: 'two', StartDate: '2026-10-01T19:30:00Z' },
    ],
    channels
  );
  assert.deepEqual(
    rows.map((r) => [r.id, r.rank]),
    [
      ['two', 1],
      ['one', 3],
      ['three', 4],
    ]
  );
  assert.equal(rows[0].distance, 0);
});

test('XMLTV sub-title carries a fixture through the guide parser without leaking to the next listing', async () => {
  const titles: string[] = [];
  async function* xml() {
    yield '<tv><programme start="20261001200000 +0000" channel="a"><title>NFL</title><sub-title>Giants @ Jets</sub-title></programme>';
    yield '<programme start="20261001230000 +0000" channel="a"><title>News</title></programme></tv>';
  }
  await readXmltv(xml(), {
    wants: () => true,
    channel() {},
    programme: (p) => titles.push(p.title),
  });
  assert.deepEqual(titles, ['NFL · Giants @ Jets', 'News']);
  assert.equal(
    rankChannels(game, [{ ...listing, Name: titles[0] }], channels)[0].rank,
    1
  );
});
