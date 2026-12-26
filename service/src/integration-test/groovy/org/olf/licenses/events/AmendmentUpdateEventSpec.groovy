package org.olf.licenses.events

import grails.testing.mixin.integration.Integration
import groovy.util.logging.Slf4j
import groovyx.net.http.HttpException
import spock.lang.Stepwise

/**
 * UPDATE events for LicenseAmendment.
 */
@Slf4j
@Integration
@Stepwise
class AmendmentUpdateEventSpec extends LicenseEventBaseSpec {

    void 'nested PUT /licenses/licenses/{id} emits amendment UPDATE with old and new'() {
        given: 'a license carrying one amendment named A'
            String licenseName = "kafka-am-update-${System.currentTimeMillis()}".toString()
            def license = doPost('/licenses/licenses', [
                name     : licenseName,
                status   : 'Active',
                type     : 'Local',
                startDate: '2019-01-01'
            ])
            String originalName = "amendment-A-${System.currentTimeMillis()}".toString()
            def withAmendment = doPut("/licenses/licenses/${license.id}", [
                amendments: [[
                    name     : originalName,
                    status   : 'Active',
                    startDate: '2020-01-01'
                ]]
            ])
            String amendmentId = (withAmendment.amendments as List)[0].id
            amendmentId != null

        when: 'we rename the amendment to B through the parent license'
            String newName = "${originalName}-B".toString()
            def updated = doPut("/licenses/licenses/${license.id}", [
                amendments: [[
                    id  : amendmentId,
                    name: newName
                ]]
            ])

        then: 'the rename took effect'
            (updated.amendments as List).find { it.id == amendmentId }?.name == newName

        when: 'we consume the UPDATE event off the amendment topic'
            String topic = topicFor('amendment')
            Map event = pollForUpdateEvent(topic, amendmentId)

        then: 'envelope is UPDATE with both sides populated'
            event != null
            event.tenant == expectedEventTenant
            event.old != null
            event.new != null

        and: 'the same amendment on both sides'
            event.old.id == amendmentId
            event.new.id == amendmentId

        and: 'the name diff is observable — also guards the same-instance-mutation gotcha'
            event.old.name == originalName
            event.new.name == newName

        and: 'the owner linkage survives the update'
            event.old.owner?.id == license.id
            event.new.owner?.id == license.id
    }

    void 'PUT touching only the license emits no amendment UPDATE'() {
        given: 'a license carrying one amendment'
            String licenseName = "kafka-am-noop-${System.currentTimeMillis()}".toString()
            def license = doPost('/licenses/licenses', [
                name     : licenseName,
                status   : 'Active',
                type     : 'Local',
                startDate: '2019-01-01'
            ])
            def withAmendment = doPut("/licenses/licenses/${license.id}", [
                amendments: [[
                    name     : "amendment-untouched-${System.currentTimeMillis()}".toString(),
                    status   : 'Active',
                    startDate: '2020-01-01'
                ]]
            ])
            String amendmentId = (withAmendment.amendments as List)[0].id

        when: 'we snapshot the topic then change a license scalar only'
            String topic = topicFor('amendment')
            long snapshotTs = System.currentTimeMillis()
            doPut("/licenses/licenses/${license.id}", [description: 'license-only edit'])

        and: 'we drain the amendment topic for a few seconds'
            List<Map> events = pollForEvents(topic, Integer.MAX_VALUE, 6_000L)

        then: 'the untouched amendment produced no UPDATE — the changed-only guard held'
            events.findAll {
                (it.eventTs as long) >= snapshotTs &&
                it.type == 'UPDATE' &&
                it.new?.id == amendmentId
            }.isEmpty()
    }
    
    void 'full-record PUT changing only a license field emits no amendment UPDATE'() {
        given: 'a license carrying one amendment'
            String licenseName = "kafka-am-fullrecord-${System.currentTimeMillis()}".toString()
            def license = doPost('/licenses/licenses', [
                name     : licenseName,
                status   : 'Active',
                type     : 'Local',
                startDate: '2019-01-01'
            ])
            String amendmentName = "amendment-fullrecord-${System.currentTimeMillis()}".toString()
            def withAmendment = doPut("/licenses/licenses/${license.id}", [
                amendments: [[
                    name     : amendmentName,
                    status   : 'Active',
                    startDate: '2020-01-01'
                ]]
            ])
            String amendmentId = (withAmendment.amendments as List)[0].id

        when: 'we snapshot the topic, then add a doc to the license and send the amendment back untouched'
            String topic = topicFor('amendment')
            long snapshotTs = System.currentTimeMillis()
            doPut("/licenses/licenses/${license.id}", [
                description: 'license-only edit via full record',
                docs       : [[name: 'test-doc']],
                amendments : [[
                    id       : amendmentId,
                    name     : amendmentName,
                    status   : 'Active',
                    startDate: '2020-01-01'
                ]]
            ])

        and: 'we drain the amendment topic for a few seconds'
            List<Map> events = pollForEvents(topic, Integer.MAX_VALUE, 6_000L)

        then: 'a lastUpdated-only difference is not a change'
            events.findAll {
                (it.eventTs as long) >= snapshotTs &&
                it.type == 'UPDATE' &&
                it.new?.id == amendmentId
            }.isEmpty()
    }

    void 'PUT /licenses/amendments/{id} emits exactly one amendment UPDATE and no license UPDATE'() {
        given: 'a license carrying one amendment'
            Map ids = createLicenseWithAmendment('direct-put')
            long snapshotTs = System.currentTimeMillis()

        when: 'we PUT the amendment endpoint directly'
            String directName = "renamed-directly-${snapshotTs}".toString()
            def updated = doPut("/licenses/amendments/${ids.amendment}", [name: directName])

        then: 'the rename succeeded'
            updated?.name == directName

        when: 'we drain both topics'
            List<Map> amendmentUpdates = updatesSince('amendment', ids.amendment as String, snapshotTs)
            List<Map> licenseUpdates = updatesSince('license', ids.license as String, snapshotTs)

        then: 'one amendment UPDATE carrying the name diff'
            amendmentUpdates.size() == 1
            amendmentUpdates[0].old.name == ids.name
            amendmentUpdates[0].new.name == directName
            amendmentUpdates[0].new.owner?.id == ids.license

        and: 'the license itself did not change'
            licenseUpdates.isEmpty()
    }

    void 'tag changes through PUT /licenses/amendments/{id} emit one UPDATE each'() {
        given: 'a license carrying one untagged amendment'
            Map ids = createLicenseWithAmendment('tags')
            String url = "/licenses/amendments/${ids.amendment}"
            long snapshotTs = System.currentTimeMillis()

        when: 'we add two tags, then remove them one by one, with the payloads the UI sends'
            def tagged = doPut(url, [tags: [[value: 'important'], [value: 'urgent']]])
            ['important', 'urgent'].each { String value ->
                def tag = (tagged.tags as List).find { it.value == value }
                doPut(url, [tags: [[id: tag.id, _delete: true]]])
            }
            List<Map> updates = updatesSince('amendment', ids.amendment as String, snapshotTs)

        then: 'each PUT produced one UPDATE with its tag diff'
            updates.collect { [tagValues(it.old), tagValues(it.new)] } == [
                [[], ['important', 'urgent']],
                [['important', 'urgent'], ['urgent']],
                [['urgent'], []]
            ]
    }

    void 'direct PUT that changes nothing emits no UPDATE'() {
        given: 'a license carrying one amendment'
            Map ids = createLicenseWithAmendment('direct-noop')
            long snapshotTs = System.currentTimeMillis()

        when: 'we PUT the name it already has'
            def updated = doPut("/licenses/amendments/${ids.amendment}", [name: ids.name])

        then: 'the request succeeded without an event'
            updated?.name == ids.name
            updatesSince('amendment', ids.amendment as String, snapshotTs).isEmpty()
    }

    void 'direct PUT failing validation emits no UPDATE'() {
        given: 'a license carrying one amendment'
            Map ids = createLicenseWithAmendment('direct-invalid')
            long snapshotTs = System.currentTimeMillis()

        when: 'we PUT a null name'
            doPut("/licenses/amendments/${ids.amendment}", [name: null])

        then: 'the request is rejected'
            HttpException e = thrown()
            e.statusCode == 422

        and: 'no event was published'
            updatesSince('amendment', ids.amendment as String, snapshotTs).isEmpty()
    }

    void 'amendment changed through the parent license still emits exactly one UPDATE'() {
        given: 'a license carrying one amendment'
            Map ids = createLicenseWithAmendment('nested-once')
            long snapshotTs = System.currentTimeMillis()

        when: 'we rename the amendment through the license'
            doPut("/licenses/licenses/${ids.license}", [
                amendments: [[id: ids.amendment, name: "${ids.name}-renamed".toString()]]
            ])

        then: 'one UPDATE, not a duplicate'
            updatesSince('amendment', ids.amendment as String, snapshotTs).size() == 1
    }

    private Map createLicenseWithAmendment(String label) {
        String suffix = "${label}-${System.currentTimeMillis()}".toString()
        def license = doPost('/licenses/licenses', [
            name     : "kafka-am-${suffix}".toString(),
            status   : 'Active',
            type     : 'Local',
            startDate: '2019-01-01'
        ])
        String amendmentName = "amendment-${suffix}".toString()
        def withAmendment = doPut("/licenses/licenses/${license.id}", [
            amendments: [[name: amendmentName, status: 'Active', startDate: '2020-01-01']]
        ])
        [license: license.id, amendment: (withAmendment.amendments as List)[0].id, name: amendmentName]
    }

    /** Drains the topic for the full timeout, so the count is exact. */
    private List<Map> updatesSince(String entity, String id, long since) {
        pollForEvents(topicFor(entity), Integer.MAX_VALUE, 6_000L).findAll {
            (it.eventTs as long) >= since && it.type == 'UPDATE' && it.new?.id == id
        }
    }

    private static List<String> tagValues(Object snapshot) {
        (snapshot.tags as List).collect { it.value as String }.sort()
    }

    private Map pollForUpdateEvent(String topic, String amendmentId, long timeoutMs = 15_000L) {
        long deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            List<Map> events = pollForEvents(topic, Integer.MAX_VALUE, 6_000L)
            Map match = events.find { it.type == 'UPDATE' && it.new?.id == amendmentId }
            if (match != null) return match
        }
        return null
    }
}