CREATE TABLE dept_badges (
  department_id     UUID                NOT NULL REFERENCES departments (id),
  name              TEXT                NOT NULL,
  level             INT                 NOT NULL,

  PRIMARY KEY (department_id, name),
  UNIQUE (department_id, level)
);
