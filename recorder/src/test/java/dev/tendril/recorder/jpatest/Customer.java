package dev.tendril.recorder.jpatest;

import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;

import java.util.ArrayList;
import java.util.List;

@Entity
public class Customer {
    @Id
    public Long id;
    public String name;
    public int level;
    @ManyToOne(fetch = FetchType.LAZY)
    public Customer referrer;
    @OneToMany(mappedBy = "referrer")
    public List<Customer> referred = new ArrayList<>();

    public Customer() {
    }

    public Customer(Long id, String name, int level, Customer referrer) {
        this.id = id;
        this.name = name;
        this.level = level;
        this.referrer = referrer;
    }
}
