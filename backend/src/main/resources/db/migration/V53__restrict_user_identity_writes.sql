REVOKE INSERT, UPDATE ON public.users FROM app_user;
ALTER TABLE public.users ALTER COLUMN status SET DEFAULT 'ACTIVE';
GRANT INSERT (email, first_name, last_name, phone),
      UPDATE (first_name, last_name, phone, updated_at) ON public.users TO app_user;

CREATE FUNCTION public.manage_user_status(target uuid, requested text) RETURNS public.users
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE subject public.users;
BEGIN
  IF public.platform_identity_allowed('platform:user:manage') IS NOT TRUE
     OR target=public.execution_user() THEN
    RAISE EXCEPTION 'Independent platform administrator required' USING ERRCODE='42501';
  END IF;
  SELECT * INTO STRICT subject FROM public.users WHERE id=target FOR UPDATE;
  IF requested IS NULL OR requested NOT IN ('ACTIVE','BLOCKED','DELETED') OR subject.status='DELETED' THEN
    RAISE EXCEPTION 'Invalid identity transition' USING ERRCODE='23514';
  END IF;
  IF subject.status<>requested THEN
    UPDATE public.users SET status=requested, updated_at=clock_timestamp(),
      auth_version=auth_version+CASE WHEN requested='ACTIVE' THEN 0 ELSE 1 END
      WHERE id=target RETURNING * INTO subject;
    IF requested IN ('BLOCKED','DELETED') THEN
      UPDATE public.identity_tokens SET revoked_at=clock_timestamp()
        WHERE user_id=target AND consumed_at IS NULL AND revoked_at IS NULL;
    END IF;
  END IF;
  RETURN subject;
END $$;

CREATE FUNCTION public.invalidate_own_sessions() RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE revision bigint;
BEGIN
  IF current_setting('app.scope',true) IS DISTINCT FROM 'IDENTITY'
     OR public.execution_identity_valid() IS NOT TRUE THEN
    RAISE EXCEPTION 'Active identity required' USING ERRCODE='42501';
  END IF;
  UPDATE public.users SET auth_version=auth_version+1, updated_at=clock_timestamp()
    WHERE id=public.execution_user() AND status='ACTIVE'
      AND auth_version=NULLIF(current_setting('app.authentication_version',true),'')::bigint
    RETURNING auth_version INTO STRICT revision;
  RETURN revision;
END $$;
REVOKE ALL ON FUNCTION public.manage_user_status(uuid,text), public.invalidate_own_sessions() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.manage_user_status(uuid,text), public.invalidate_own_sessions() TO app_user;
