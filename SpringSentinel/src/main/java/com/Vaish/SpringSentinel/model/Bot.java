package com.Vaish.SpringSentinel.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.*;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Entity
@Table(name = "bots")
@Data
public class Bot {

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @NotBlank(message = "Bot name cannot be empty")
    private String name;

    @Column(name = "persona_description",
            columnDefinition = "TEXT")
    private String personaDescription;
}
