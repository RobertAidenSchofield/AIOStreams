import test from 'node:test';
import assert from 'node:assert/strict';
import { parseStandings, parseSummary } from './sports-details.js';
import {
  parseScoreboard,
  rankChannels,
  createChannelRanker,
  canDiscover,
  canWatch,
  sportsLeagues,
} from './sports.js';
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

test('live actions require a live event and completed or postponed events do not resolve', () => {
  assert.equal(canWatch(game), true);
  assert.equal(canWatch({ ...game, state: 'pre' }), false);
  assert.equal(canDiscover({ ...game, state: 'pre' }), true);
  assert.deepEqual(
    rankChannels({ ...game, state: 'post' }, [listing], channels),
    []
  );
  const [postponed] = parseScoreboard({
    events: [
      {
        ...event,
        status: { type: { state: 'pre', name: 'STATUS_POSTPONED' } },
      },
    ],
  });
  assert.equal(canDiscover(postponed), false);
});

test('Onda aliases and the shared competition catalog cover international listings', () => {
  assert.equal(Object.keys(sportsLeagues).length, 159);
  assert.equal(new Set(Object.values(sportsLeagues)).size, 159);
  const club = (name: string) => ({ name, aliases: [name], score: '' });
  const fixture = {
    ...game,
    home: club('Borussia Dortmund'),
    away: club('Paris Saint-Germain'),
  };
  assert.equal(
    rankChannels(fixture, [{ ...listing, Name: 'PSG vs BVB' }], channels)[0]
      .rank,
    1
  );
});

test('tennis isolates main-draw singles on the requested day and marks tournament-only coverage', () => {
  const match = {
    date: kickoff,
    id: 'm1',
    competitors: ['Ada Green', 'Bea Smith'].map((displayName, i) => ({
      homeAway: i ? 'away' : 'home',
      athlete: { displayName },
      linescores: [{ value: 6 }],
    })),
  };
  const groupings = [
    {
      grouping: { slug: 'mens-singles' },
      competitions: [
        match,
        { ...match, id: 'm2', date: '2026-09-29T12:00Z' },
        { ...match, id: 'm3', round: { displayName: 'Qualifying' } },
      ],
    },
  ];
  const feed = { events: [{ id: 't', name: 'US Open', groupings }] };
  const games = parseScoreboard(feed, 'ATP Tour', '20261001');
  assert.equal(games.length, 1);
  assert.equal(games[0].home.score, '6');
  assert.equal(parseScoreboard(feed, 'WTA Tour', '20261001').length, 0);
  assert.equal(
    rankChannels(
      games[0],
      [{ ...listing, Name: 'Tennis US Open' }],
      channels
    )[0].rank,
    5
  );
});

test('racing sessions distinguish qualifying and race broadcasts', () => {
  const races = parseScoreboard(
    {
      events: [
        {
          ...event,
          name: 'Monaco Grand Prix',
          competitions: ['Qual', 'Race'].map((abbreviation) => ({
            id: abbreviation,
            type: { abbreviation },
          })),
        },
      ],
    },
    'Formula 1',
    '20261001'
  );
  const practice = {
    ...listing,
    Name: 'F1 Monaco Grand Prix',
    EpisodeTitle: 'Qualifying',
  };
  assert.equal(rankChannels(races[0], [practice], channels).length, 1);
  assert.equal(rankChannels(races[1], [practice], channels).length, 0);
  assert.equal(
    rankChannels(
      races[1],
      [{ ...listing, Name: 'Formula One Monaco GP Race' }],
      channels
    ).length,
    1
  );
});

test('standings use supplied positions and summary keeps scoreless statistics', () => {
  const entries = ['B', 'A'].map((displayName, i) => ({
    team: { displayName },
    stats: [
      { name: 'playoffSeed', displayValue: String(2 - i) },
      { name: 'points', displayValue: '-1' },
    ],
  }));
  const rows = parseStandings({
    children: [{ name: 'East', standings: { entries } }],
  });
  assert.deepEqual(
    rows.map((r) => r.name),
    ['A', 'B']
  );
  assert.equal(rows[0].record, '');
  const summary = parseSummary({
    boxscore: {
      teams: [{ statistics: [{ label: 'Shots', displayValue: '0' }] }],
    },
  });
  assert.equal(summary.teams[0].stats[0].value, '0');
});

test('shared guide matching preserves each kickoff window and programme selection', () => {
  const later = { ...game, id: 'late', start: game.start + 3 * 3600000 };
  const replay = {
    ...listing,
    StartDate: '2026-10-01T23:00:00Z',
    EndDate: '2026-10-02T01:00:00Z',
  };
  const rank = createChannelRanker([listing, replay], channels);
  assert.deepEqual(rank(game), rankChannels(game, [listing], channels));
  assert.deepEqual(rank(later), rankChannels(later, [replay], channels));
  assert.equal(rank(later)[0].programme, replay);
});

test('scoreboard retains team artwork and structured scores', () => {
  const [game] = parseScoreboard({
    events: [
      {
        ...event,
        competitions: [
          {
            competitors: [
              {
                homeAway: 'home',
                team: {
                  displayName: 'Jets',
                  logo: 'https://a.espncdn.com/jets.png',
                },
                score: { displayValue: '17' },
              },
              {
                homeAway: 'away',
                team: {
                  displayName: 'Giants',
                  logos: [{ href: 'https://a.espncdn.com/giants.png' }],
                },
                score: { value: 0 },
              },
            ],
          },
        ],
      },
    ],
  });
  assert.equal(game.home.logo, 'https://a.espncdn.com/jets.png');
  assert.equal(game.away.logo, 'https://a.espncdn.com/giants.png');
  assert.equal(game.home.score, '17');
  assert.equal(game.away.score, '0');
});

test('scoreboard includes broadcast labels and only valid team colors', () => {
  const [match] = parseScoreboard({
    events: [
      {
        ...event,
        competitions: [
          {
            broadcasts: [{ names: ['ESPN', 'ESPN'] }, { names: ['ABC'] }],
            competitors: event.competitions[0].competitors.map((side) => ({
              ...side,
              team: {
                ...side.team,
                color: side.homeAway === 'home' ? '123abc' : 'not-a-color',
              },
            })),
          },
        ],
      },
    ],
  });
  assert.deepEqual(match.broadcasters, ['ESPN', 'ABC']);
  assert.equal(match.home.color, '123abc');
  assert.equal(match.away.color, undefined);
});
