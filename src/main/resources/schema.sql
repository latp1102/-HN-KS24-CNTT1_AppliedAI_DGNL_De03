drop table if exists tickets;
drop table if exists articles;

create table articles (
    id bigint auto_increment primary key,
    title varchar(200) not null ,
    category varchar(20) not null ,
    content varchar(2000) not null
);

create table tickets (
    id bigint auto_increment primary key,
    customer_email varchar(150) not null,
    subject varchar(200) not null,
    body varchar(4000) not null,
    category varchar(20),
    priority varchar(10) not null,
    status varchar(15) not null,
    assignee varchar(150),
    created_at timestamp not null,
    resolved_at timestamp
);
