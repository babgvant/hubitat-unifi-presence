// Exercise the actual app with Hubitat scheduling and asynchronous HTTP mocked.
def source = new File('apps/UniFi-Presence-App.groovy')
int passed = 0
def fixture = {
    Map f = [clock: 1000000L, state: [:], jobs: [:], requests: [], warnings: [],
             children: [:], writes: [], failPost: false, failGet: false, failSchedule: false]
    Map settings = [pollSeconds: 30, host: 'console', username: 'user', password: 'secret',
                    devices: 'phone:Phone\ntablet:Tablet']
    Map vars = [state: f.state, settings: settings,
        definition: { Map ignored -> }, preferences: { Closure ignored -> },
        now: { -> f.clock },
        schedule: { String cron, String handler -> f.jobs[handler] = [recurring: true, cron: cron] },
        runIn: { delay, String handler ->
            if (f.failSchedule) throw new IllegalStateException('schedule failed')
            f.jobs[handler] = [delay: delay]
        },
        unschedule: { String handler = null ->
            if (handler) f.jobs.remove(handler) else f.jobs.clear()
        },
        asynchttpPost: { handler, params, data ->
            if (f.failPost) throw new IllegalStateException('request failed')
            f.requests << [handler: handler, data: data]
        },
        asynchttpGet: { handler, params, data ->
            if (f.failGet) throw new IllegalStateException('request failed')
            f.requests << [handler: handler, data: data]
        },
        getChildDevice: { String dni -> f.children[dni] },
        getChildDevices: { -> [] },
        addChildDevice: { ns, type, dni, options ->
            f.children[dni] = [setPresence: { boolean present -> f.writes << [dni, present] }]
        },
        log: [warn: { msg -> f.warnings << msg.toString() }, info: { msg -> }, debug: { msg -> }]]
    f.app = new GroovyShell(new Binding(vars)).parse(source)
    f.app.run()
    f.app.initialize()
    return f
}
def response = { Map values = [:] ->
    new Expando(status: values.status ?: 200, headers: values.headers ?: ['Set-Cookie': 'TOKEN=test'],
        hasError: { -> values.error ?: false }, getErrorMessage: { -> 'HTTP failure' },
        getJson: { ->
            if (values.badJson) throw new IllegalArgumentException('bad JSON')
            values.containsKey('json') ? values.json : [data: [[name: 'phone']]]
        })
}
def test = { String name, Closure body ->
    body()
    passed++
    println "PASS: ${name}"
}
def login = { f ->
    f.app.poll()
    f.app.loginResponseHandler(response(), f.requests.last().data)
}

test('normal login and fetch schedule the next poll') {
    def f = fixture()
    assert f.jobs.pollWatchdog.recurring
    login(f)
    f.app.clientsResponseHandler(response(), f.requests.last().data)
    assert f.jobs.poll.delay == 30
    assert !f.state.pollInFlight
    assert f.writes == [['unifi-presence-phone', true], ['unifi-presence-tablet', false]]
}
test('request dispatch exceptions clear session and retry') {
    [false, true].each { fresh ->
        def f = fixture()
        f.state.cookie = fresh ? 'TOKEN=test' : null
        f.failPost = !fresh
        f.failGet = fresh
        f.app.poll()
        assert !f.state.pollInFlight && !f.state.cookie
        assert f.jobs.poll.delay == 30
        assert f.warnings.any { it.contains('Poll request failed') }
    }
}
test('login callback exceptions recover') {
    def f = fixture()
    f.app.poll()
    def broken = new Expando(hasError: { -> throw new IllegalStateException('broken callback') })
    f.app.loginResponseHandler(broken, f.requests.last().data)
    assert !f.state.pollInFlight && f.jobs.poll.delay == 30
}
test('bad JSON and missing client data preserve presence and retry') {
    [[badJson: true], [json: [:]]].each { bad ->
        def f = fixture()
        login(f)
        f.app.clientsResponseHandler(response(bad), f.requests.last().data)
        assert f.writes.empty
        assert !f.state.pollInFlight && f.jobs.poll.delay == 30
    }
}
test('a broken child does not prevent updates to other children') {
    def f = fixture()
    f.children['unifi-presence-phone'] = [setPresence: { present -> throw new IllegalStateException('child failed') }]
    login(f)
    f.app.clientsResponseHandler(response(), f.requests.last().data)
    assert f.writes == [['unifi-presence-tablet', false]]
    assert !f.state.pollInFlight && f.jobs.poll.delay == 30
}
test('watchdog waits for active cycles then recovers a missing callback') {
    def f = fixture()
    f.app.poll()
    def old = f.requests.last().data
    f.app.poll()
    f.app.pollWatchdog()
    assert f.requests.size() == 1
    f.clock += 60001L
    f.app.pollWatchdog()
    assert f.requests.size() == 2
    assert f.requests.last().data.cycle != old.cycle
    f.app.loginResponseHandler(response(), old)
    assert f.requests.size() == 2 && !f.state.cookie
}
test('watchdog respects long polling intervals and recovers a lost scheduled job') {
    def f = fixture()
    f.app.binding.settings.pollSeconds = 300
    login(f)
    f.app.clientsResponseHandler(response(), f.requests.last().data)
    int count = f.requests.size()
    f.jobs.remove('poll')
    f.clock += 359999L
    f.app.pollWatchdog()
    assert f.requests.size() == count
    f.clock += 2L
    f.app.pollWatchdog()
    assert f.requests.size() == count + 1
}
test('401 retries once and preserves the cycle identifier') {
    def f = fixture()
    login(f)
    def data = f.requests.last().data
    f.app.clientsResponseHandler(response(status: 401, error: true), data)
    assert f.requests.last().data == data + [retried: true]
    f.app.loginResponseHandler(response(), f.requests.last().data)
    int count = f.requests.size()
    f.app.clientsResponseHandler(response(status: 401, error: true), f.requests.last().data)
    assert f.requests.size() == count
    assert !f.state.pollInFlight && f.jobs.poll.delay == 30
}
test('settings update invalidates old responses and reinstalls watchdog') {
    def f = fixture()
    f.app.poll()
    def old = f.requests.last().data
    f.app.updated()
    assert f.jobs.pollWatchdog.recurring && f.jobs.poll.delay == 2
    f.app.poll()
    int count = f.requests.size()
    f.app.loginResponseHandler(response(), old)
    assert f.requests.size() == count && !f.state.cookie
}
test('watchdog survives retry scheduling exceptions') {
    def f = fixture()
    f.failPost = true
    f.failSchedule = true
    try { f.app.poll() } catch (IllegalStateException expected) { }
    assert f.jobs.pollWatchdog.recurring
    f.failPost = false
    f.failSchedule = false
    f.clock = f.state.pollDeadline + 1L
    f.app.pollWatchdog()
    assert f.requests.size() == 1
}
test('invalid polling interval is clamped to a positive delay') {
    def f = fixture()
    f.app.binding.settings.pollSeconds = -1
    login(f)
    f.app.clientsResponseHandler(response(), f.requests.last().data)
    assert f.jobs.poll.delay == 1
}
println "${passed} polling recovery tests passed"
