CREATE OR REPLACE FUNCTION payout_record(payout uuid, token uuid, expected_fence bigint, result text, remote_reference text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); p public.payout_requests; accepted boolean; final_state text; evidence uuid;
BEGIN
 SELECT * INTO p FROM public.payout_requests WHERE id=payout AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR p.state NOT IN ('IN_FLIGHT','UNKNOWN') OR token IS NULL
 OR p.lease_token IS DISTINCT FROM token OR p.fence IS DISTINCT FROM expected_fence
 OR p.lease_until IS NULL OR p.lease_until<=clock_timestamp() OR p.outcome IS NOT NULL
 THEN RETURN false; END IF;
 IF result IS NULL OR result NOT IN ('CONFIRMED_SUCCESS','FINAL_DECLINE','PENDING','UNKNOWN','TRANSIENT_FAILURE','CONFIGURATION_ERROR','VALIDATION_REJECTED')
 OR (remote_reference IS NOT NULL AND length(remote_reference) NOT BETWEEN 1 AND 255) OR (result='CONFIRMED_SUCCESS' AND remote_reference IS NULL)
 THEN RAISE EXCEPTION 'Invalid provider observation' USING ERRCODE='22023'; END IF;
 accepted:=p.provider_reference IS NULL OR remote_reference IS NULL OR p.provider_reference=remote_reference;
 INSERT INTO public.payout_observations(id,payout_id,fence,action,outcome,provider_reference,accepted)
 VALUES(gen_random_uuid(),p.id,p.fence,CASE WHEN p.state='IN_FLIGHT' THEN 'SUBMIT' ELSE 'QUERY' END,result,remote_reference,accepted);
 final_state:=CASE result WHEN 'CONFIRMED_SUCCESS' THEN 'SUCCEEDED' WHEN 'FINAL_DECLINE' THEN 'FAILED' ELSE NULL END;
 UPDATE public.payout_requests SET state=CASE WHEN NOT accepted THEN 'UNKNOWN' WHEN final_state IS NOT NULL THEN final_state WHEN result='PENDING' THEN 'PENDING' ELSE 'UNKNOWN' END,
 provider_reference=COALESCE(p.provider_reference,remote_reference),review_required=NOT accepted OR result IN ('CONFIGURATION_ERROR','VALIDATION_REJECTED'),
 lease_token=NULL,lease_until=NULL,next_attempt_at=clock_timestamp()+interval '2 seconds' WHERE id=p.id;
 IF accepted AND final_state IS NOT NULL THEN
 evidence:=public.payout_event(p.id,CASE final_state WHEN 'SUCCEEDED' THEN 'RESERVATION_SUCCEEDED' ELSE 'RESERVATION_FAILED' END);
 UPDATE public.payout_requests SET outcome=final_state,result_event_id=evidence WHERE id=p.id;
 ELSE evidence:=public.payout_event(p.id,'RESERVATION_UNKNOWN'); PERFORM public.ledger_settle_reservation(evidence); END IF;
 PERFORM public.treasury_audit(p.id,'PAYOUT_OBSERVED'); RETURN true;
END $$;
