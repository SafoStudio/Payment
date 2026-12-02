CREATE FUNCTION register_identity(email text,first_name text,last_name text,password_hash text)
RETURNS SETOF users LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  IF COALESCE(current_setting('app.scope',true),'')<>'' OR email<>lower(btrim(email))
    OR length(first_name) NOT BETWEEN 2 AND 100 OR length(last_name) NOT BETWEEN 2 AND 100
    OR password_hash IS NULL OR length(password_hash)<50 THEN
    RAISE EXCEPTION 'Invalid identity registration' USING ERRCODE='22023'; END IF;
  RETURN QUERY INSERT INTO public.users(email,first_name,last_name,password_hash,status)
    VALUES($1,$2,$3,$4,'ACTIVE') RETURNING *;
END $$;
REVOKE ALL ON FUNCTION register_identity(text,text,text,text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION register_identity(text,text,text,text) TO app_user;
