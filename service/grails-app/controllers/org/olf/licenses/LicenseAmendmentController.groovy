package org.olf.licenses

import com.k_int.accesscontrol.core.PolicyRestriction
import com.k_int.accesscontrol.grails.AccessPolicyAwareController

import static org.springframework.http.HttpStatus.*

import com.k_int.web.toolkit.refdata.RefdataValue

import grails.gorm.multitenancy.CurrentTenant
import grails.gorm.transactions.Transactional
import org.grails.web.json.JSONObject
import org.olf.licenses.events.LicenseAmendmentEventService
import org.olf.licenses.events.LicenseEventService
import org.olf.licenses.events.LicenseSnapshotBuilder

@CurrentTenant
class LicenseAmendmentController extends AccessPolicyAwareController<LicenseAmendment> {

  LicenseAmendmentEventService licenseAmendmentEventService
  LicenseEventService licenseEventService

  LicenseAmendmentController() {
    super(LicenseAmendment)
  }

  /**
   * Wraps {@code super.update()} to publish a Kafka UPDATE domain event, as
   * {@code LicenseController.update()} does for amendments edited through the
   * parent license. The UI saves amendment tags through this endpoint.
   */
  @Transactional
  def update() {
    Map<String, Object> oldSnapshot =
      licenseAmendmentEventService.captureSnapshotAndDiscard(LicenseAmendment.get(params.id))

    super.update()

    if (oldSnapshot == null) return
    if (response.status < 200 || response.status >= 300) return

    Map<String, Object> newSnapshot =
      licenseAmendmentEventService.captureSnapshotAndDiscard(LicenseAmendment.get(params.id))

    // Skips the event when nothing but lastUpdated differs.
    licenseAmendmentEventService.publishUpdates(
      [(params.id as String): oldSnapshot],
      [(params.id as String): newSnapshot]
    )
  }

  private static final Map<String, List<String>> CLONE_GROUPING = [    
    amendmentInfo: ['name', 'type', 'description', 'status'],
    internalContacts: ['contacts'],
    organizations: ['orgs'],
    coreDocs: ['docs'],
    terms: ['customProperties'],
    amendmentDateInfo: ['endDateSemantics', 'startDate', 'endDate']
//    supplementaryDocs: ['supplementaryDocs']
  ]

  @Transactional
  def doClone () {
    // Ensure access control applies to correct resource
    params.setProperty('id', params.get('licenseAmendmentId'))

    def cloneAccess = canAccess(EnumSet.of(
      PolicyRestriction.READ,
      PolicyRestriction.CREATE
    ))

    if (cloneAccess.values().every()) {

    final Set<String> props = []
    final String amendmentId = params.get("licenseAmendmentId")
    if (amendmentId) {
      
      // Grab the JSON body.
      JSONObject body = request.JSON
      
      // Build up a list of properties from the incoming json object.
      for (Map.Entry<String, Boolean> entry : body.entrySet()) {
        
        if (entry.value == true) {
        
          final String fieldOrGroup = entry.key
          if (CLONE_GROUPING.containsKey(fieldOrGroup)) {
            // Add the group instead.
            props.addAll( CLONE_GROUPING[fieldOrGroup] )
          } else {
            // Assume single field.
            props << fieldOrGroup
          }
        }
      }

        log.debug "Attempting to clone amendment ${amendmentId} using props ${props}"
        LicenseAmendment source = queryForResource(amendmentId)
        // Not discarded: the clone references this license as its owner.
        Map<String, Object> oldLicense = LicenseSnapshotBuilder.snapshot(source.owner)
        LicenseAmendment instance = source.clone(props)

        instance.save()
      if (instance.hasErrors()) {
        transactionStatus.setRollbackOnly()
        respond instance.errors, view:'edit' // STATUS CODE 422 automatically when errors rendered.
        return
      }

      Map<String, Object> newLicense = oldLicense + [
        amendments: (oldLicense.amendments + [[id: instance.id]]).sort { it.id }
      ]
      licenseEventService.publishUpdate(oldLicense, newLicense)

      respond instance, [status: OK]
      return
    }

      respond ([statusCode: 404])
    }

    // Access denied handling (same as Agreements)
    List<PolicyRestriction> failedChecks = cloneAccess
      .entrySet()
      .stream()
      .filter(entry -> !entry.getValue())
      .map(Map.Entry::getKey)
      .toList() as List<PolicyRestriction>

    String message = "${failedChecks.collect { "PolicyRestriction.${it}" }.join(', ')} check(s) failed in access control"

    respond ([ message: message ], status: FORBIDDEN )
  }
}