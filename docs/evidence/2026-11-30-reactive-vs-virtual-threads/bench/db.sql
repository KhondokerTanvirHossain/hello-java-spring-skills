CREATE TABLE patient (
    id            integer      PRIMARY KEY,
    full_name     varchar(120) NOT NULL,
    date_of_birth date         NOT NULL
);
INSERT INTO patient (id, full_name, date_of_birth)
SELECT i, 'Patient ' || i, DATE '1950-01-01' + i FROM generate_series(1, 10000) AS i;
