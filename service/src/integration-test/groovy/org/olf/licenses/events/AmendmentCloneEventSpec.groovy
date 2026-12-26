package org.olf.licenses.events

import grails.testing.mixin.integration.Integration
import groovy.util.logging.Slf4j
import groovyx.net.http.HttpException
import spock.lang.Stepwise

/**
 * Events for POST /licenses/amendments/{id}/clone.
 */
@Slf4j
@Integration
@Stepwise
class AmendmentCloneEventSpec extends LicenseEventBaseSpec {

    private static final Map CLONE_BODY = [amendmentInfo: true, amendmentDateInfo: true]

    void 'clone emits one amendment CREATE and one license UPDATE differing only in amendments'() {
        given: 'a license carrying one amendment'
            Map ids = createLicenseWithAmendment("clone-${System.currentTimeMillis()}".toString())
            long snapshotTs = System.currentTimeMillis()

        when: 'we clone the amendment'
            def cloned = doPost("/licenses/amendments/${ids.amendment}/clone", CLONE_BODY)

        then: 'a new amendment was persisted on the same license'
            cloned?.id != null
            cloned.id != ids.amendment
            amendmentIds(doGet("/licenses/licenses/${ids.license}")) == [ids.amendment, cloned.id].sort()

        when: 'we drain both topics'
            List<Map> amendmentEvents = eventsSince('amendment', snapshotTs) { it.new?.owner?.id == ids.license }
            List<Map> licenseEvents = eventsSince('license', snapshotTs) { it.new?.id == ids.license }

        then: 'the clone produced a single amendment CREATE'
            amendmentEvents.collect { [it.type, it.new.id] } == [['CREATE', cloned.id]]

        and: 'the license produced a single UPDATE'
            licenseEvents.collect { it.type } == ['UPDATE']
            licenseEvents[0].tenant == expectedEventTenant

        and: 'only the amendments list differs'
            amendmentIds(licenseEvents[0].old) == [ids.amendment]
            amendmentIds(licenseEvents[0].new) == [ids.amendment, cloned.id].sort()
            withoutAmendments(licenseEvents[0].old) == withoutAmendments(licenseEvents[0].new)
    }

    void 'failed clone emits no events'() {
        given: 'an amendment whose name no longer fits the column once prefixed with "Copy of: "'
            Map ids = createLicenseWithAmendment("clone-fail-${System.currentTimeMillis()}-".padRight(255, 'x'))
            long snapshotTs = System.currentTimeMillis()

        when: 'we clone the amendment'
            doPost("/licenses/amendments/${ids.amendment}/clone", CLONE_BODY)

        then: 'the request fails'
            thrown(HttpException)

        and: 'nothing was persisted'
            amendmentIds(doGet("/licenses/licenses/${ids.license}")) == [ids.amendment]

        and: 'nothing was published'
            eventsSince('amendment', snapshotTs) { it.new?.owner?.id == ids.license }.isEmpty()
            eventsSince('license', snapshotTs) { it.new?.id == ids.license }.isEmpty()
    }

    private Map createLicenseWithAmendment(String amendmentName) {
        def license = doPost('/licenses/licenses', [
            name     : "kafka-am-clone-${System.currentTimeMillis()}".toString(),
            status   : 'Active',
            type     : 'Local',
            startDate: '2019-01-01'
        ])
        def withAmendment = doPut("/licenses/licenses/${license.id}", [
            amendments: [[name: amendmentName, status: 'Active', startDate: '2020-01-01']]
        ])
        [license: license.id, amendment: (withAmendment.amendments as List)[0].id]
    }

    /** Drains the topic for the full timeout, so the count is exact. */
    private List<Map> eventsSince(String entity, long since, Closure<Boolean> matching) {
        pollForEvents(topicFor(entity), Integer.MAX_VALUE, 6_000L).findAll {
            (it.eventTs as long) >= since && matching(it)
        }
    }

    private static List<String> amendmentIds(Object license) {
        (license.amendments as List).collect { it.id as String }.sort()
    }

    private static Map withoutAmendments(Object license) {
        (license as Map).findAll { it.key != 'amendments' }
    }
}
