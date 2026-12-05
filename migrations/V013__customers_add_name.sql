-- P19 EXPAND: thêm cột mới + trigger giữ 2 cột luôn giống nhau, để app v1 (full_name) và v2 (name) chạy cùng lúc.
SET LOCAL lock_timeout = '2s';

ALTER TABLE customers ADD COLUMN name text;

CREATE FUNCTION customers_sync_name() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    NEW.name      := coalesce(NEW.name, NEW.full_name);       -- v1 thêm khách: chỉ có full_name
    NEW.full_name := coalesce(NEW.full_name, NEW.name);       -- v2 thêm khách: chỉ có name (full_name NOT NULL)
  ELSIF NEW.full_name IS DISTINCT FROM OLD.full_name AND NEW.name IS NOT DISTINCT FROM OLD.name THEN
    NEW.name := NEW.full_name;                                -- v1 sửa cột cũ
  ELSIF NEW.name IS DISTINCT FROM OLD.name AND NEW.full_name IS NOT DISTINCT FROM OLD.full_name THEN
    NEW.full_name := NEW.name;                                -- v2 sửa cột mới
  END IF;
  RETURN NEW;
END $$;

CREATE TRIGGER customers_sync_name
  BEFORE INSERT OR UPDATE ON customers
  FOR EACH ROW EXECUTE FUNCTION customers_sync_name();
