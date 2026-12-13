\set ON_ERROR_STOP on
CREATE ROLE fixture_publisher LOGIN IN ROLE notify_publisher;
CREATE ROLE fixture_reader LOGIN IN ROLE notify_recipient;
CREATE ROLE fixture_worker_a LOGIN IN ROLE notify_worker;
CREATE ROLE fixture_worker_b LOGIN IN ROLE notify_worker;
CREATE ROLE fixture_nogrant LOGIN IN ROLE notify_publisher,notify_recipient,notify_worker;
INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent)
 SELECT oid,rolname,'00000000-0000-0000-0000-000000000100','00000000-0000-0000-0000-000000000101','alerts/security','00000000-0000-0000-0000-000000000102',true,true
 FROM pg_roles WHERE rolname='fixture_publisher';
INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active)
 SELECT oid,rolname,'00000000-0000-0000-0000-000000000100','00000000-0000-0000-0000-000000000101',true FROM pg_roles WHERE rolname='fixture_reader';
INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active)
 SELECT oid,rolname,'00000000-0000-0000-0000-000000000100',true FROM pg_roles WHERE rolname IN ('fixture_worker_a','fixture_worker_b');
