package se.fk.rimfrost.framework.regel.maskinell.logic;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.fk.rimfrost.framework.handlaggning.exception.HandlaggningException;
import se.fk.rimfrost.framework.handlaggning.model.*;
import se.fk.rimfrost.framework.regel.RegelErrorInformation;
import se.fk.rimfrost.framework.regel.Utfall;
import se.fk.rimfrost.framework.regel.error.RegelFelkod;
import se.fk.rimfrost.framework.regel.logic.RegelRequestHandlerBase;
import se.fk.rimfrost.framework.regel.logic.dto.RegelDataRequest;
import se.fk.rimfrost.framework.regel.logic.entity.CloudEventData;
import se.fk.rimfrost.framework.regel.maskinell.logic.dto.RegelMaskinellErrorResult;
import se.fk.rimfrost.framework.regel.maskinell.logic.dto.RegelMaskinellResult;
import se.fk.rimfrost.framework.regel.maskinell.logic.dto.RegelMaskinellSuccessResult;
import se.fk.rimfrost.framework.regel.maskinell.logic.helpers.retry.Result;
import se.fk.rimfrost.framework.regel.maskinell.logic.helpers.retry.RetriesExhaustedException;
import se.fk.rimfrost.framework.regel.maskinell.logic.helpers.retry.RetryUtil;
import se.fk.rimfrost.framework.regel.presentation.kafka.RegelRequestHandlerInterface;
import java.util.List;
import java.util.UUID;

@SuppressWarnings("unused")
@ApplicationScoped
public class RegelMaskinellRequestHandler extends RegelRequestHandlerBase implements RegelRequestHandlerInterface
{
   @Inject
   RegelMaskinellServiceInterface regelService;

   @Inject
   RegelMaskinellMapper maskinellMapper;

   @ConfigProperty(name = "rimfrost.framework.regel.maskinell.retry.intervals")
   List<Integer> retryIntervals;

   Logger logger = LoggerFactory.getLogger(RegelMaskinellRequestHandler.class);

   /**
    * Processes an incoming maskinell regel request end-to-end: fetches handläggning data,
    * invokes the regel logic, updates handläggning, and publishes the result or an error response.
    *
    * @param request the incoming regel data request containing handläggning ID, base URL, and process metadata
    */
   @Override
   public void handleRegelRequest(RegelDataRequest request)
   {
      // Hämta handläggningsinformation
      CloudEventData cloudevent;
      try
      {
         cloudevent = createCloudEvent(request);
      }
      catch (Exception e)
      {
         logger.error(
               "Failed to create cloud event data from RegelDataRequest for handlaggning. Handlaggning id: {}, kogitoproc instance id: {}, aktivitet id: {}",
               request.handlaggningId(), request.kogitoprocinstanceid(), request.aktivitetId(), e);
         return;
      }

      try
      {
         Handlaggning handlaggning = null;
         try
         {
            handlaggning = RetryUtil.getWithRetries(
                  () -> getHandlaggning(request.handlaggningInstanceBaseUrl(), request.handlaggningId()), retryIntervals);
         }
         catch (RetriesExhaustedException e)
         {
            logger.error("Failed to read handlaggning. Handlaggning id: {}, kogitoproc instance id: {}, aktivitet id: {}",
                  request.handlaggningId(), request.kogitoprocinstanceid(), request.aktivitetId());
            var regelErrorInfo = createRegelErrorInformation(RegelFelkod.RIMFROST_HANDLAGGNING_READ_FAILURE,
                  "Failed to read handlaggning. Handlaggning id: " + request.handlaggningId()
                        + ", kogitoproc instance id: " + request.kogitoprocinstanceid() + ", aktivitet id: "
                        + request.aktivitetId());
            trySendErrorResponse(request.handlaggningId(), cloudevent, regelErrorInfo);
            return;
         }

         var uppgift = createUppgift(request.aktivitetId(), null);

         // Uppdatera handläggningsinformation
         var regelMaskinellRequest = maskinellMapper.toRegelMaskinellRequest(handlaggning, uppgift,
               request.kogitoprocinstanceid());

         RegelMaskinellResult regelResult;
         try
         {
            regelResult = regelService.processRegel(regelMaskinellRequest);
         }
         catch (Exception e)
         {
            logger.error("Failed to process regel request. Handlaggning id: {}, kogitoproc instance id: {}, aktivitet id: {}",
                  request.handlaggningId(), request.kogitoprocinstanceid(), request.aktivitetId(), e);
            var regelErrorInfo = createRegelErrorInformation(RegelFelkod.RIMFROST_OTHER,
                  "Failed to process regel request. Handlaggning id: " + request.handlaggningId()
                        + ", kogitoproc instance id: " + request.kogitoprocinstanceid() + ", aktivitet id: "
                        + request.aktivitetId());
            trySendErrorResponse(request.handlaggningId(), cloudevent, regelErrorInfo);
            return;
         }

         if (regelResult instanceof RegelMaskinellErrorResult)
         {
            trySendErrorResponse(request.handlaggningId(), cloudevent,
                  ((RegelMaskinellErrorResult) regelResult).regelErrorInformation());
            return;
         }

         var regelSuccessResult = (RegelMaskinellSuccessResult) regelResult;

         try
         {
            RetryUtil.runWithRetries(
                  () -> updateHandlaggning(request.handlaggningInstanceBaseUrl(), regelSuccessResult.handlaggningUpdate(),
                        request.handlaggningId()),
                  retryIntervals);
         }
         catch (HandlaggningUpdateConflictException e)
         {
            logger.error(
                  "Failed to write handlaggning update due to version conflict. Regel service programming fault? Handlaggning id: {}, kogitoproc instance id: {}, aktivitet id: {}",
                  request.handlaggningId(), request.kogitoprocinstanceid(), request.aktivitetId());

            var regelErrorInfo = createRegelErrorInformation(RegelFelkod.RIMFROST_HANDLAGGNING_WRITE_FAILURE,
                  "Failed to write handlaggning update due to version conflict. Regel service programming fault? Handlaggning id: "
                        + request.handlaggningId()
                        + ", kogitoproc instance id: " + request.kogitoprocinstanceid() + ", aktivitet id: "
                        + request.aktivitetId());
            trySendErrorResponse(request.handlaggningId(), cloudevent, regelErrorInfo);
            return;
         }
         catch (RetriesExhaustedException e)
         {
            logger.error("Failed to write handlaggning update. Handlaggning id: {}, kogitoproc instance id: {}, aktivitet id: {}",
                  request.handlaggningId(), request.kogitoprocinstanceid(), request.aktivitetId());

            var regelErrorInfo = createRegelErrorInformation(RegelFelkod.RIMFROST_HANDLAGGNING_WRITE_FAILURE,
                  "Failed to write handlaggning update. Handlaggning id: " + request.handlaggningId()
                        + ", kogitoproc instance id: " + request.kogitoprocinstanceid() + ", aktivitet id: "
                        + request.aktivitetId());
            trySendErrorResponse(request.handlaggningId(), cloudevent, regelErrorInfo);
            return;
         }

         // Avsluta regel
         trySendRegelResponse(request.handlaggningId(), cloudevent, regelSuccessResult.utfall());
      }
      catch (Exception e)
      {
         logger.error(
               "Failed to handle regel data request for handlaggning due to unexpected error. Handlaggning id: {}, kogitoproc instance id: {}, aktivitet id: {}",
               request.handlaggningId(), request.kogitoprocinstanceid(), request.aktivitetId(), e);

         var regelErrorInfo = createRegelErrorInformation(RegelFelkod.RIMFROST_OTHER,
               "Failed to handle regel data request for handlaggning due to unexpected error. Handlaggning id: "
                     + request.handlaggningId() + ", kogitoproc instance id: " + request.kogitoprocinstanceid()
                     + ", aktivitet id: " + request.aktivitetId());
         trySendErrorResponse(request.handlaggningId(), cloudevent, regelErrorInfo);
         return;
      }
   }

   /**
    * Attempts to read a {@link Handlaggning}, returning an empty {@link Result} on failure so
    * that {@link RetryUtil} can retry the call.
    *
    * @param baseUrl         per-request base URL of the target handläggning instance
    * @param handlaggningId  ID of the handläggning to fetch
    * @return a successful {@link Result} wrapping the handläggning, or an empty result on error
    */
   private Result<Handlaggning> getHandlaggning(String baseUrl, UUID handlaggningId)
   {
      try
      {
         return Result.of(handlaggningAdapter.readHandlaggning(baseUrl, handlaggningId));
      }
      catch (HandlaggningException e)
      {
         logger.warn("Failed to read handlaggning for handlaggning id: {}", handlaggningId, e);

         return Result.empty();
      }
   }

   /**
    * Attempts to apply a {@link HandlaggningUpdate}, returning {@code false} on transient failure
    * so that {@link RetryUtil} can retry the call. Throws {@link HandlaggningUpdateConflictException}
    * on a version conflict, which must not be retried.
    *
    * @param baseUrl         per-request base URL of the target handläggning instance
    * @param handlaggning    the update to apply
    * @param handlaggningId  ID of the handläggning being updated (used in log messages)
    * @return {@code true} on success, {@code false} on transient failure
    */
   private boolean updateHandlaggning(String baseUrl, HandlaggningUpdate handlaggning, UUID handlaggningId)
   {
      try
      {
         handlaggningAdapter.updateHandlaggning(baseUrl, handlaggning);
         return true;
      }
      catch (HandlaggningException e)
      {
         logger.warn("Failed to update handlaggning for handlaggning id: {}", handlaggningId, e);

         if (e.getErrorType() == HandlaggningException.ErrorType.CONFLICT)
         {
            throw new HandlaggningUpdateConflictException();
         }
      }

      return false;
   }

   private void trySendRegelResponse(UUID handlaggningId, CloudEventData cloudEventData, Utfall utfall)
   {
      try
      {
         sendResponse(handlaggningId, cloudEventData, utfall);
      }
      catch (Exception e)
      {
         logger.error("Failed to send regel response for handlaggning with id: {}", handlaggningId, e);
      }
   }

   private void trySendErrorResponse(UUID handlaggningId, CloudEventData cloudEventData, RegelErrorInformation regelErrorInfo)
   {
      try
      {
         sendErrorResponse(handlaggningId, cloudEventData, regelErrorInfo);
      }
      catch (Exception e)
      {
         logger.error("Failed to send regel error response for handlaggning with id: {}", handlaggningId, e);
      }
   }
}
